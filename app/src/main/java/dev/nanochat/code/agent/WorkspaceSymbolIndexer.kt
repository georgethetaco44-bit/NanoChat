package dev.nanochat.code.agent

import dev.nanochat.ai.PromptFormat
import dev.nanochat.ai.miniapp.MiniAppHtml
import dev.nanochat.code.workspace.CodeWorkspaceBackend
import java.util.Locale

/**
 * Builds a compact, prompt-budgeted structural index of workspace files and key symbols
 * (Python classes/functions, HTML mini-app titles/NanoKit usage/IDs/JS functions, and
 * JS/TS/Kotlin/Java declarations) for planner and orchestrator context.
 */
object WorkspaceSymbolIndexer {
    private const val MAX_PY_SYMBOLS = 6
    private const val MAX_HTML_IDS = 10
    private const val MAX_HTML_FUNCTIONS = 6
    private const val MAX_CODE_DECLS = 6
    private const val MAX_PY_PARAMS_CHARS = 48

    private val WHITESPACE_REGEX = Regex("\\s+")
    private val PY_TOP_CLASS_REGEX = Regex("""^class\s+([A-Za-z_][A-Za-z0-9_]*)\b""")
    private val PY_TOP_DEF_REGEX = Regex("""^(async\s+)?def\s+([A-Za-z_][A-Za-z0-9_]*)\s*\(([^)\r\n]*)(\))?""")

    private val HTML_ID_ATTR_REGEX = Regex("""\bid\s*=\s*(?:"([^"]+)"|'([^']+)')""", RegexOption.IGNORE_CASE)
    private val JS_FUNCTION_REGEX = Regex("""\bfunction\s*\*?\s*([A-Za-z_$][A-Za-z0-9_$]*)\s*\(""")

    private val CODE_TYPE_DECL_REGEX = Regex(
        """^(?:(?:export\s+(?:default\s+)?|public\s+|private\s+|protected\s+|internal\s+|open\s+|abstract\s+|final\s+|sealed\s+|data\s+|enum\s+|annotation\s+|value\s+|inner\s+|static\s+|declare\s+)*)(class|interface|object)\s+([A-Za-z_$][A-Za-z0-9_$]*)\b""",
    )
    private val KOTLIN_FUN_DECL_REGEX = Regex(
        """^(?:(?:public|private|protected|internal|override|open|final|abstract|suspend|inline|noinline|crossinline|infix|operator|tailrec|external|actual|expect)\s+)*fun\s+(?:<[^>\r\n]{1,60}>\s+)?(?:[A-Za-z_][A-Za-z0-9_]{0,40}\.\s*)?([A-Za-z_][A-Za-z0-9_]*)\s*\(""",
    )
    private val JS_TS_FUNCTION_DECL_REGEX = Regex(
        """^(?:(?:export\s+(?:default\s+)?|async\s+|declare\s+)*)function\s*\*?\s*([A-Za-z_$][A-Za-z0-9_$]*)\s*\(""",
    )

    suspend fun buildIndex(
        backend: CodeWorkspaceBackend,
        maxFiles: Int = 30,
        maxChars: Int = 1_600,
    ): String {
        val files = backend.readAllTextFiles(maxFiles = maxFiles, maxFileChars = 24_000)
        return buildIndexFromMap(files = files, maxChars = maxChars)
    }

    fun buildIndexFromMap(
        files: Map<String, String>,
        maxChars: Int = 1_600,
    ): String {
        if (maxChars <= 0) return ""
        if (files.isEmpty()) return PromptFormat.clamp("(empty workspace)", maxChars).first

        val lines = buildList {
            for (path in files.keys.sorted()) {
                val content = files[path].orEmpty()
                val lineCount = content.count { it == '\n' } + if (content.isEmpty()) 0 else 1
                val ext = path.substringAfterLast('.', "").lowercase(Locale.ROOT)
                val metadata = extractMetadata(ext = ext, content = content)
                if (metadata.isNotEmpty()) {
                    add("- $path ($lineCount lines): $metadata")
                } else {
                    add("- $path ($lineCount lines)")
                }
            }
        }
        return PromptFormat.clamp(lines.joinToString("\n"), maxChars).first
    }

    private fun extractMetadata(ext: String, content: String): String = when (ext) {
        "py" -> extractPythonMetadata(content)
        "html", "htm" -> extractHtmlMetadata(content)
        "js", "ts", "jsx", "tsx", "kt", "java" -> extractCodeDeclMetadata(content)
        else -> ""
    }

    private fun extractPythonMetadata(content: String): String {
        val symbols = LinkedHashSet<String>()
        for (rawLine in content.lineSequence()) {
            val line = rawLine.trimEnd('\r')
            val classMatch = PY_TOP_CLASS_REGEX.find(line)
            if (classMatch != null) {
                symbols.add("class ${classMatch.groupValues[1]}")
                if (symbols.size >= MAX_PY_SYMBOLS) break
                continue
            }
            val defMatch = PY_TOP_DEF_REGEX.find(line)
            if (defMatch != null) {
                val prefix = if (defMatch.groupValues[1].isNotEmpty()) "async def" else "def"
                val name = defMatch.groupValues[2]
                val rawParams = defMatch.groupValues[3].trim().replace(WHITESPACE_REGEX, " ")
                val closedOnSameLine = defMatch.groupValues[4] == ")"
                val params = when {
                    !closedOnSameLine -> "..."
                    rawParams.length > MAX_PY_PARAMS_CHARS ->
                        rawParams.take(MAX_PY_PARAMS_CHARS - 3).trimEnd() + "..."
                    else -> rawParams
                }
                symbols.add("$prefix $name($params)")
                if (symbols.size >= MAX_PY_SYMBOLS) break
            }
        }
        return symbols.joinToString(", ")
    }

    private fun extractHtmlMetadata(content: String): String {
        val parts = mutableListOf<String>()
        val title = MiniAppHtml.extractTitle(content, "")
        if (title.isNotBlank()) {
            parts.add("title=\"$title\"")
        }
        if (content.contains("NanoKit")) {
            parts.add("NanoKit")
        }
        val ids = HTML_ID_ATTR_REGEX.findAll(content)
            .map { (it.groupValues[1].ifEmpty { it.groupValues[2] }).trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_HTML_IDS)
            .toList()
        if (ids.isNotEmpty()) {
            parts.add("ids=[${ids.joinToString(", ")}]")
        }
        val functions = JS_FUNCTION_REGEX.findAll(content)
            .map { it.groupValues[1] }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_HTML_FUNCTIONS)
            .toList()
        if (functions.isNotEmpty()) {
            parts.add("functions=[${functions.joinToString(", ")}]")
        }
        return parts.joinToString("; ")
    }

    private fun extractCodeDeclMetadata(content: String): String {
        val decls = LinkedHashSet<String>()
        for (rawLine in content.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("//") || line.startsWith("/*") || line.startsWith("*")) {
                continue
            }
            val typeMatch = CODE_TYPE_DECL_REGEX.find(line)
            if (typeMatch != null) {
                decls.add("${typeMatch.groupValues[1]} ${typeMatch.groupValues[2]}")
                if (decls.size >= MAX_CODE_DECLS) break
                continue
            }
            val ktFunMatch = KOTLIN_FUN_DECL_REGEX.find(line)
            if (ktFunMatch != null) {
                decls.add("fun ${ktFunMatch.groupValues[1]}()")
                if (decls.size >= MAX_CODE_DECLS) break
                continue
            }
            val jsFnMatch = JS_TS_FUNCTION_DECL_REGEX.find(line)
            if (jsFnMatch != null) {
                decls.add("function ${jsFnMatch.groupValues[1]}()")
                if (decls.size >= MAX_CODE_DECLS) break
            }
        }
        return decls.joinToString(", ")
    }
}
