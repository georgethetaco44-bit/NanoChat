package dev.nanochat.ai.sandbox

import org.json.JSONObject

data class CodeExecutionRequest(
    val code: String,
    val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    val maxOutputChars: Int = DEFAULT_MAX_OUTPUT_CHARS,
    val files: Map<String, String> = emptyMap(),
) {
    companion object {
        const val DEFAULT_TIMEOUT_MS = 8_000L
        const val DEFAULT_MAX_OUTPUT_CHARS = 65_536
    }
}

data class CodeExecutionResult(
    val ok: Boolean,
    val stdout: String = "",
    val stderr: String = "",
    val result: String? = null,
    val error: String? = null,
    val timedOut: Boolean = false,
    val truncated: Boolean = false,
    val durationMs: Long = 0L,
    val writtenFiles: Map<String, String> = emptyMap(),
)

interface CodeSandbox {
    suspend fun execute(request: CodeExecutionRequest): CodeExecutionResult
    fun release() = Unit
}

object SandboxJsonCodec {
    fun encodeRequestJson(request: CodeExecutionRequest): String {
        val root = JSONObject()
            .put("code", request.code)
            .put("timeout_ms", request.timeoutMs)
            .put("max_output_chars", request.maxOutputChars)
        if (request.files.isNotEmpty()) {
            val filesObj = JSONObject()
            for ((name, content) in request.files) {
                filesObj.put(name, content)
            }
            root.put("files", filesObj)
        }
        return root.toString()
    }

    fun decodeResultJson(json: String): CodeExecutionResult =
        runCatching {
            val obj = JSONObject(json)
            CodeExecutionResult(
                ok = obj.optBoolean("ok", false),
                stdout = obj.optNonNullString("stdout"),
                stderr = obj.optNonNullString("stderr"),
                result = obj.optNullableString("result"),
                error = obj.optNullableString("error"),
                timedOut = obj.optBoolean("timed_out", false),
                truncated = obj.optBoolean("truncated", false),
                durationMs = obj.optLong("duration_ms", 0L),
                writtenFiles = decodeWrittenFiles(obj.optJSONObject("written_files")),
            )
        }.getOrElse { e ->
            CodeExecutionResult(
                ok = false,
                error = "Failed to decode sandbox response: ${e.message ?: e.javaClass.simpleName}",
            )
        }

    private fun decodeWrittenFiles(obj: JSONObject?): Map<String, String> {
        if (obj == null || obj.length() == 0) return emptyMap()
        return buildMap {
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (!obj.isNull(key)) {
                    put(key, obj.optString(key, ""))
                }
            }
        }
    }

    private fun JSONObject.optNonNullString(key: String): String =
        if (isNull(key)) "" else optString(key, "")

    private fun JSONObject.optNullableString(key: String): String? =
        if (isNull(key) || !has(key)) null else optString(key, "").takeIf { it.isNotEmpty() }
}
