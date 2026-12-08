package dev.nanochat.ai

import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.GenAiException

/** Which Gemini Nano variant to use. Maps to ML Kit's ModelPreference. */
/**
 * [historyCap] is the most prompt tokens we send. It comes from needle-recall tests on a
 * Pixel 11 Pro (2026-11): both models accept ~32K, but Fast recalls reliably only to ~8K
 * and Full only to ~24K.
 */
enum class NanoMode(val label: String, val historyCap: Int) {
    FAST("Fast", 8_000),
    FULL("Full", 24_000);

    fun toggled() = if (this == FAST) FULL else FAST

    companion object {
        fun parse(value: String?) = entries.firstOrNull { it.name == value } ?: FULL
    }
}

/** Which AICore release channel a client ended up on. */
enum class Channel { PREVIEW, STABLE }

enum class Role { USER, MODEL }

/** [images] are paths of JPEG files; ML Kit charges ~[IMAGE_TOKENS] tokens for each. */
data class Turn(val role: Role, val text: String, val images: List<String> = emptyList())

/** Measured on nano-v4: an image costs about this many tokens whatever its size. */
const val IMAGE_TOKENS = 270

/** Most images the app sends in one request (5 was verified to work on both models). */
const val MAX_IMAGES_PER_REQUEST = 4

/** Mode, thinking, web-search, and sequential agent choice for a chat. */
data class ChatOptions(
    val mode: NanoMode,
    val thinking: Boolean,
    val web: Boolean,
    val agent: Boolean = false,
)

data class WebSource(val title: String, val url: String, val snippet: String = "")

enum class ActionCardKind { ALARM, TIMER, CALENDAR_EVENT, EMAIL, SMS, CODE_RUN, AGENT_TRACE, MINI_APP, SVG_CHART, CODE_PLAN, SUBAGENT_RUN, FILE_CHANGES, RUN_SUMMARY }

enum class CodeInteractionMode(val label: String) {
    ASK("Ask"),
    PLAN("Plan"),
    CODE("Code");

    companion object {
        fun parse(value: String?): CodeInteractionMode =
            entries.firstOrNull { it.name == value } ?: CODE
    }
}

data class ToolCallRecord(
    val id: String,
    val name: String,
    val args: Map<String, Any?> = emptyMap(),
)

data class ToolResponseRecord(
    val id: String,
    val name: String,
    val response: Map<String, Any> = emptyMap(),
)

data class ToolRoundExchange(
    val calls: List<ToolCallRecord>,
    val responses: List<ToolResponseRecord>,
)

data class ActionCard(
    val kind: ActionCardKind,
    val title: String,
    val subtitle: String = "",
    val params: Map<String, String> = emptyMap(),
)

/** The reply so far while streaming. */
data class ChatSnapshot(
    val text: String,
    val thoughts: String,
    /** What the model is doing besides writing, e.g. "Searching the web for …". */
    val activity: String? = null,
    val searchQuery: String? = null,
    val sources: List<WebSource> = emptyList(),
    val actionCards: List<ActionCard> = emptyList(),
)

data class GenerationOptions(
    val mode: NanoMode,
    val thinking: Boolean,
    val systemPrompt: String? = null,
    val temperature: Float? = null,
    val maxOutputTokens: Int? = null,
    val sessionId: String? = null,
    val enablePrefixCaching: Boolean = false,
)

/** What a given mode looks like on this device right now. */
data class ModelInfo(
    val mode: NanoMode,
    val channel: Channel,
    val status: Int,
    val baseModelName: String? = null,
    val thinkingAvailable: Boolean? = null,
    val systemPromptAvailable: Boolean? = null,
    val tokenLimit: Int? = null,
    val functionCallingAvailable: Boolean? = null,
    val prefixCachingAvailable: Boolean? = null,
) {
    val isReady get() = status == FeatureStatus.AVAILABLE
}

/** User-facing errors, mapped from AICore error codes. */
class NanoException(val kind: Kind, message: String, cause: Throwable? = null) : Exception(message, cause) {
    enum class Kind { BUSY, BACKGROUND, QUOTA, TOO_LARGE, NOT_READY, NEEDS_UPDATE, SEARCH, OTHER }

    companion object {
        fun from(e: GenAiException): NanoException {
            val (kind, msg) = when (e.errorCode) {
                GenAiException.ErrorCode.BUSY ->
                    Kind.BUSY to "Nano is busy (another app may be using it). Try again in a moment."
                GenAiException.ErrorCode.BACKGROUND_USE_BLOCKED ->
                    Kind.BACKGROUND to "Nano only runs while NanoChat is on screen."
                GenAiException.ErrorCode.PER_APP_BATTERY_USE_QUOTA_EXCEEDED ->
                    Kind.QUOTA to "On-device AI quota reached for now. Try again later."
                GenAiException.ErrorCode.REQUEST_TOO_LARGE ->
                    Kind.TOO_LARGE to "That message is too long for Nano's context window."
                GenAiException.ErrorCode.NOT_AVAILABLE, GenAiException.ErrorCode.NOT_SUPPORTED ->
                    Kind.NOT_READY to "This model isn't available yet. Check the model status banner."
                GenAiException.ErrorCode.NEEDS_SYSTEM_UPDATE, GenAiException.ErrorCode.AICORE_INCOMPATIBLE ->
                    Kind.NEEDS_UPDATE to "Update Android AICore and Private Compute Services from the Play Store."
                GenAiException.ErrorCode.NOT_ENOUGH_DISK_SPACE ->
                    Kind.OTHER to "Not enough storage to download the model."
                else -> Kind.OTHER to (e.message ?: "Generation failed (code ${e.errorCode}).")
            }
            return NanoException(kind, msg, e)
        }
    }
}
