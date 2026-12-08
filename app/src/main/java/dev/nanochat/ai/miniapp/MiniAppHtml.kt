package dev.nanochat.ai.miniapp

/** Result of extracting and statically validating an offline HTML/CSS/JS mini-app. */
data class MiniAppValidationResult(
    val ok: Boolean,
    val html: String,
    val title: String,
    val errors: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
    val declaredIds: Set<String> = emptySet(),
)

/** Material color palette bridged into CSS custom properties inside the mini-app sandbox. */
data class MiniAppThemeColors(
    val isDark: Boolean,
    val backgroundHex: String,
    val surfaceHex: String,
    val surfaceHighHex: String,
    val onSurfaceHex: String,
    val onSurfaceVariantHex: String,
    val primaryHex: String,
    val onPrimaryHex: String,
    val outlineHex: String,
    val errorHex: String,
)

/**
 * Pure-Kotlin extraction, static validation, DOM ID verification, JS bracket checking,
 * and offline CSP/theme document wrapper for sandboxed HTML mini-apps.
 */
object MiniAppHtml {
    const val MAX_HTML_CHARS = 32_768
    const val DEFAULT_FILENAME = "app.html"
    const val SANDBOX_CSP =
        "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; " +
            "img-src data: blob:; font-src data:; media-src 'none'; connect-src 'none'; " +
            "frame-src 'none'; object-src 'none'; base-uri 'none'; form-action 'none';"

    private val HTML_FENCE_REGEX = Regex("```html?\\s*\\r?\\n([\\s\\S]*?)```", RegexOption.IGNORE_CASE)
    private val GENERIC_FENCE_REGEX = Regex("```[a-zA-Z0-9_+-]*\\s*\\r?\\n([\\s\\S]*?)```")
    private val UNCLOSED_HTML_FENCE_PREFIX = Regex("^\\s*```html?\\s*\\r?\\n", RegexOption.IGNORE_CASE)
    private val UNCLOSED_FENCE_SUFFIX = Regex("\\r?\\n```\\s*$")

    private val HTML_TAG_MARKER = Regex("<(?:!doctype\\s+html|html|head|body|div|main|form|section|script|input|button|select|canvas|svg)\\b", RegexOption.IGNORE_CASE)
    private val FRAGMENT_CONTAINER_REGEX = Regex("<(?:div|main|form|section|table)\\b", RegexOption.IGNORE_CASE)
    private val FRAGMENT_INTERACTIVE_REGEX = Regex("<(?:input|button|select|textarea|script|canvas|svg)\\b", RegexOption.IGNORE_CASE)

    private val DOCTYPE_OR_HTML_START = Regex("<!doctype\\s+html\\b|<html\\b", RegexOption.IGNORE_CASE)
    private val HTML_OPEN_REGEX = Regex("<html\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val HTML_CLOSE_REGEX = Regex("</html\\s*>", RegexOption.IGNORE_CASE)
    private val HEAD_OPEN_REGEX = Regex("<head(?:\\s[^>]*)?>", RegexOption.IGNORE_CASE)

    private val SCRIPT_OPEN_REGEX = Regex("<script(?:\\s+[^>]*)?>", RegexOption.IGNORE_CASE)
    private val SCRIPT_CLOSE_REGEX = Regex("</script\\s*>", RegexOption.IGNORE_CASE)
    private val SCRIPT_BLOCK_REGEX = Regex("<script(?:\\s+[^>]*)?>([\\s\\S]*?)</script\\s*>", RegexOption.IGNORE_CASE)

    private val STYLE_OPEN_REGEX = Regex("<style(?:\\s+[^>]*)?>", RegexOption.IGNORE_CASE)
    private val STYLE_CLOSE_REGEX = Regex("</style\\s*>", RegexOption.IGNORE_CASE)
    private val STYLE_BLOCK_REGEX = Regex("<style(?:\\s+[^>]*)?>([\\s\\S]*?)</style\\s*>", RegexOption.IGNORE_CASE)

    private val TITLE_TAG_REGEX = Regex("<title(?:\\s[^>]*)?>([\\s\\S]*?)</title\\s*>", RegexOption.IGNORE_CASE)
    private val HEADING_TAG_REGEX = Regex("<h[12](?:\\s[^>]*)?>([\\s\\S]*?)</h[12]\\s*>", RegexOption.IGNORE_CASE)
    private val STRIP_TAGS_REGEX = Regex("<[^>]+>")

    private val EXTERNAL_SCRIPT_SRC_REGEX = Regex("<script\\b[^>]*\\bsrc\\s*=\\s*[\"']?(?:https?:|//)", RegexOption.IGNORE_CASE)
    private val EXTERNAL_LINK_HREF_REGEX = Regex("<link\\b[^>]*\\bhref\\s*=\\s*[\"']?(?:https?:|//)", RegexOption.IGNORE_CASE)
    private val IFRAME_TAG_REGEX = Regex("<iframe\\b", RegexOption.IGNORE_CASE)
    private val NETWORK_JS_REGEX = Regex("\\b(?:fetch\\s*\\(|XMLHttpRequest\\b|WebSocket\\b)")
    private val EVAL_CALL_REGEX = Regex("(?<![.\\w$])\\beval\\s*\\(")
    private val NEW_FUNCTION_REGEX = Regex("(?<![.\\w$])\\b(?:new\\s+)?Function\\s*\\(")
    private val CANVAS_CSS_VAR_REGEX = Regex("\\.(?:fillStyle|strokeStyle)\\s*=\\s*[\"']\\s*var\\s*\\(", RegexOption.IGNORE_CASE)
    private val BLOCKED_DIALOG_REGEX = Regex("(?<![.\\w$])\\b(?:alert|confirm|prompt)\\s*\\(")
    private val HTML_DATA_ACTION_ATTR_REGEX = Regex(
        "\\bdata-(val|value|action|cmd|op|key|fn|func|mode|tool)\\s*=\\s*(?:\"([^\"]+)\"|'([^']+)')",
        RegexOption.IGNORE_CASE,
    )
    private val CASE_FOLD_JS_REGEX = Regex("\\.(?:toLowerCase|toUpperCase)\\s*\\(")
    private val DATA_ACTION_WORDS = setOf(
        "clear", "allclear", "ac", "ce", "del", "delete", "backspace", "reset",
        "equals", "calculate", "calc", "undo", "redo", "erase", "eraser",
        "pause", "resume", "restart", "stop", "start", "toggle",
        "negate", "invert", "plot", "graph", "table",
    )
    private val IMMEDIATE_RAF_REGEX = Regex("\\brequestAnimationFrame\\s*\\(\\s*[A-Za-z_$][A-Za-z0-9_$]*\\s*\\(\\s*\\)\\s*\\)")
    private val NANOKIT_MEMBER_REGEX = Regex("\\bNanoKit\\.([A-Za-z_$][A-Za-z0-9_$]*)(?:\\.([A-Za-z_$][A-Za-z0-9_$]*))?")
    private val NANOKIT_DOM_ID_REGEX = Regex("\\bNanoKit\\.(?:canvas|controls|swipe|chart)\\s*\\(\\s*[\"']#?([A-Za-z_][A-Za-z0-9_-]*)[\"']")
    private val CONTROLS_ASSIGN_PREFIX_REGEX = Regex(
        "(?:^|[;\\n\\r{}()])\\s*(?:const|let|var)\\s+([A-Za-z_$][A-Za-z0-9_$]*)\\s*=\\s*$",
    )
    private val BARE_SFX_CALL_REGEX = Regex("(?<![.\\w$])\\bsfx\\s*\\.\\s*(?:beep|jump|coin|hit|win|click)\\s*\\(")
    private val SFX_DECL_REGEX = Regex("\\b(?:const|let|var|function)\\s+sfx\\b|\\bwindow\\.sfx\\s*=")
    private val UNCLOSED_HTML_FENCE_ANY_REGEX = Regex("```html?\\s*\\r?\\n[\\s\\S]*$", RegexOption.IGNORE_CASE)
    private val BARE_HTML_DOC_REGEX = Regex("(?:<!doctype\\s+html\\b|<html\\b)[\\s\\S]*?(?:</html\\s*>|$)", RegexOption.IGNORE_CASE)
    private val HTML_COMMENT_REGEX = Regex("<!--[\\s\\S]*?-->")
    private val CSS_COMMENT_REGEX = Regex("/\\*[\\s\\S]*?\\*/")
    private val WHITESPACE_RUN_REGEX = Regex("\\s+")

    private val UI_OR_VISUAL_REGEX = Regex("<(?:input|button|select|textarea|canvas|svg|table|output|meter|progress)\\b", RegexOption.IGNORE_CASE)
    private val INTERACTIVE_CONTROL_REGEX = Regex("<(?:input|button|select)\\b", RegexOption.IGNORE_CASE)
    private val INLINE_HANDLER_REGEX = Regex("\\bon(?:input|change|click)\\s*=", RegexOption.IGNORE_CASE)

    private val HTML_ID_ATTR_REGEX = Regex("\\bid\\s*=\\s*(?:\"([^\"]+)\"|'([^']+)')", RegexOption.IGNORE_CASE)
    private val JS_PROP_ID_REGEX = Regex("\\.id\\s*=\\s*[\"']([^\"']+)[\"']")
    private val JS_ATTR_ID_REGEX = Regex("\\bid\\s*=\\s*[\"']([^\"']+)[\"']")
    private val JS_SET_ATTR_ID_REGEX = Regex("\\bsetAttribute\\s*\\(\\s*[\"']id[\"']\\s*,\\s*[\"']([^\"']+)[\"']\\s*\\)")
    private val JS_GET_BY_ID_REGEX = Regex("\\bgetElementById\\s*\\(\\s*[\"']([^\"']+)[\"']\\s*\\)")
    private val JS_QUERY_HASH_REGEX = Regex("\\bquerySelector(?:All)?\\s*\\(\\s*[\"']#([A-Za-z_][A-Za-z0-9_-]*)[\"']\\s*\\)")

    private val REGEX_PRECEDING_KEYWORDS = setOf(
        "return", "case", "throw", "typeof", "in", "of", "else", "do", "delete", "void", "await", "yield",
    )
    private val REGEX_PRECEDING_CHARS = setOf('=', '(', ',', ':', '!', '&', '|', '?', '{', '}', ';', '[')

    private enum class FrameKind { PAREN, BRACKET, BRACE, TEMPLATE_EXPR }

    /** Extracts a single self-contained HTML document or interactive fragment from model output. */
    fun extractHtml(raw: String): String? {
        val text = raw.trim()
        if (text.isEmpty()) return null

        val htmlFences = HTML_FENCE_REGEX.findAll(text)
            .map { it.groupValues[1].trim() }
            .filter { it.isNotEmpty() && HTML_TAG_MARKER.containsMatchIn(it) }
            .toList()
        if (htmlFences.isNotEmpty()) {
            return htmlFences.maxBy { it.length }
        }

        val genericFences = GENERIC_FENCE_REGEX.findAll(text)
            .map { it.groupValues[1].trim() }
            .filter { it.isNotEmpty() && HTML_TAG_MARKER.containsMatchIn(it) }
            .toList()
        if (genericFences.isNotEmpty()) {
            return genericFences.maxBy { it.length }
        }

        val stripped = text
            .replace(UNCLOSED_HTML_FENCE_PREFIX, "")
            .replace(UNCLOSED_FENCE_SUFFIX, "")
            .trim()

        val startMatch = DOCTYPE_OR_HTML_START.find(stripped)
        if (startMatch != null) {
            val endMatch = HTML_CLOSE_REGEX.findAll(stripped, startIndex = startMatch.range.first).lastOrNull()
            return if (endMatch != null) {
                stripped.substring(startMatch.range.first, endMatch.range.last + 1).trim()
            } else {
                stripped.substring(startMatch.range.first).trim()
            }
        }

        if (FRAGMENT_CONTAINER_REGEX.containsMatchIn(stripped) &&
            FRAGMENT_INTERACTIVE_REGEX.containsMatchIn(stripped)
        ) {
            return stripped
        }
        return null
    }

    /** Extracts a human-readable app title from `<title>` or the first heading tag. */
    fun extractTitle(html: String, fallback: String = "Mini App"): String {
        val rawTitle = TITLE_TAG_REGEX.find(html)?.groupValues?.get(1)
            ?: HEADING_TAG_REGEX.find(html)?.groupValues?.get(1)
            ?: return fallback
        val cleaned = rawTitle
            .replace(STRIP_TAGS_REGEX, " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace(Regex("\\s+"), " ")
            .trim()
        return cleaned.take(60).ifEmpty { fallback }
    }

    /** Quick predicate used by Markdown code blocks to offer a safe inline "Run" button. */
    fun looksLikeMiniApp(code: String): Boolean {
        if (code.length > MAX_HTML_CHARS) return false
        if (!FRAGMENT_INTERACTIVE_REGEX.containsMatchIn(code)) return false
        return validate(code).ok
    }

    /** Extracts and validates an offline HTML/CSS/JS mini-app for safety, syntax, and DOM consistency. */
    fun validate(rawInput: String, fallbackTitle: String = "Mini App"): MiniAppValidationResult {
        val html = extractHtml(rawInput)
        if (html.isNullOrBlank()) {
            return MiniAppValidationResult(
                ok = false,
                html = "",
                title = fallbackTitle,
                errors = listOf("No HTML document found. Output a complete <!DOCTYPE html> inside a ```html code block."),
            )
        }

        val title = extractTitle(html, fallbackTitle)
        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()

        if (html.length > MAX_HTML_CHARS) {
            errors += "HTML exceeds maximum size of $MAX_HTML_CHARS characters."
        }

        if (HTML_OPEN_REGEX.containsMatchIn(html) && !HTML_CLOSE_REGEX.containsMatchIn(html)) {
            errors += "HTML document appears truncated (missing </html>)."
        }

        val scriptOpens = SCRIPT_OPEN_REGEX.findAll(html).count()
        val scriptCloses = SCRIPT_CLOSE_REGEX.findAll(html).count()
        if (scriptOpens != scriptCloses) {
            errors += "Unclosed or mismatched <script> tag."
        }

        val styleOpens = STYLE_OPEN_REGEX.findAll(html).count()
        val styleCloses = STYLE_CLOSE_REGEX.findAll(html).count()
        if (styleOpens != styleCloses) {
            errors += "Unclosed or mismatched <style> tag."
        }

        if (EXTERNAL_SCRIPT_SRC_REGEX.containsMatchIn(html)) {
            errors += "External script URLs are blocked offline. Write all JavaScript inline inside <script>."
        }
        if (EXTERNAL_LINK_HREF_REGEX.containsMatchIn(html)) {
            errors += "External stylesheet URLs are blocked offline. Write all CSS inline inside <style>."
        }
        if (IFRAME_TAG_REGEX.containsMatchIn(html)) {
            errors += "Iframes are blocked in the mini-app sandbox."
        }

        if (!UI_OR_VISUAL_REGEX.containsMatchIn(html)) {
            errors += "No interactive or visual UI elements found (expected input, button, select, canvas, or svg)."
        }

        val scriptBodies = SCRIPT_BLOCK_REGEX.findAll(html).map { it.groupValues[1] }.toList()
        val combinedJs = scriptBodies.joinToString("\n")
        val strippedJsForNetworkCheck = stripJsComments(combinedJs)
        if (NETWORK_JS_REGEX.containsMatchIn(strippedJsForNetworkCheck)) {
            errors += "Network APIs (fetch/XHR/WebSocket) are blocked offline."
        }
        if (EVAL_CALL_REGEX.containsMatchIn(strippedJsForNetworkCheck) ||
            NEW_FUNCTION_REGEX.containsMatchIn(strippedJsForNetworkCheck)
        ) {
            errors += "Dynamic code evaluation (eval/Function) is blocked by sandbox CSP ('unsafe-eval' is disabled). Use NanoKit.evalMath(expr, vars?) or a deterministic JS parser/switch instead."
        }
        if (CANVAS_CSS_VAR_REGEX.containsMatchIn(strippedJsForNetworkCheck)) {
            errors += "Canvas 2D fillStyle/strokeStyle cannot use CSS var(--...). Use ctx.clearRect(...) or literal hex/rgb colors (or getComputedStyle)."
        }
        if (BLOCKED_DIALOG_REGEX.containsMatchIn(strippedJsForNetworkCheck)) {
            errors += "Browser alert/confirm/prompt dialogs are blocked offline. Display messages in an inline DOM banner/overlay instead."
        }
        if (IMMEDIATE_RAF_REGEX.containsMatchIn(strippedJsForNetworkCheck)) {
            errors += "Pass the function reference to requestAnimationFrame(loop), not requestAnimationFrame(loop())."
        }
        val badNkErrors = LinkedHashSet<String>()
        for (match in NANOKIT_MEMBER_REGEX.findAll(strippedJsForNetworkCheck)) {
            val top = match.groupValues[1]
            val sub = match.groupValues[2]
            if (top !in MiniAppRuntimeLib.TOP_LEVEL_MEMBERS) {
                badNkErrors += "Unknown NanoKit member 'NanoKit.$top'. Valid members: ${MiniAppRuntimeLib.TOP_LEVEL_MEMBERS.sorted().joinToString(", ")}."
            } else if (sub.isNotEmpty()) {
                val allowedSubs = MiniAppRuntimeLib.SUB_MEMBERS[top]
                if (allowedSubs != null) {
                    if (sub !in allowedSubs) {
                        badNkErrors += "Unknown NanoKit.$top method '$sub'. Valid methods: ${allowedSubs.sorted().joinToString(", ")}."
                    }
                } else if (sub !in setOf("call", "apply", "bind")) {
                    badNkErrors += "NanoKit.$top is a function, not an object — store its returned handle (e.g. const lp = NanoKit.loop(...); lp.$sub()) instead of calling NanoKit.$top.$sub()."
                }
            }
        }
        errors += badNkErrors
        val controlsErrors = LinkedHashSet<String>()
        for (call in findNanoKitControlsCalls(strippedJsForNetworkCheck)) {
            if (call.args.size >= 3 && call.args[2].trim().startsWith("{")) {
                controlsErrors += "NanoKit.controls(elOrId, preset, onPress?) 3rd argument must be an optional callback function (or omitted), not a key-map object. Leave <div id=\"pad\"></div> empty, call const pad = NanoKit.controls('pad', 'platformer'), and read pad.left / pad.right / pad.jump directly in update() (NanoKit automatically binds both touch buttons and Arrow/WASD/Space keys)."
            } else if (call.args.size < 3 && call.assignedVar != null) {
                val varName = call.assignedVar
                val escName = Regex.escape(varName)
                val readRegex = Regex(
                    "(?<![.\\w\$])$escName(?:\\s*(?:\\?\\.|\\.)\\s*(?:left|right|up|down|jump|action|pressed|onPress|el|reset)\\b|\\s*\\[)",
                )
                if (!readRegex.containsMatchIn(strippedJsForNetworkCheck)) {
                    controlsErrors += "Control handle '$varName' from NanoKit.controls(...) is never read in update()/loop. Read $varName.left, $varName.right, $varName.jump (or $varName.pressed(...)) directly inside update() instead of an unwired keys object."
                }
            }
        }
        errors += controlsErrors
        if (BARE_SFX_CALL_REGEX.containsMatchIn(strippedJsForNetworkCheck) &&
            !SFX_DECL_REGEX.containsMatchIn(strippedJsForNetworkCheck)
        ) {
            errors += "Undefined 'sfx' reference — call NanoKit.sfx.jump()/coin()/hit()/win()/click()/beep() instead of bare sfx.*."
        }

        if (INTERACTIVE_CONTROL_REGEX.containsMatchIn(html)) {
            val hasScript = scriptBodies.any { it.isNotBlank() }
            val hasInlineHandler = INLINE_HANDLER_REGEX.containsMatchIn(html)
            if (!hasScript && !hasInlineHandler) {
                errors += "Interactive controls have no JavaScript handler or <script> logic."
            }
        }

        for ((idx, body) in scriptBodies.withIndex()) {
            val balanceError = checkJsBracketBalance(body)
            if (balanceError != null) {
                errors += if (scriptBodies.size > 1) {
                    "Script #${idx + 1}: $balanceError"
                } else {
                    balanceError
                }
            }
        }

        val htmlWithoutBlocks = html
            .replace(SCRIPT_BLOCK_REGEX, " ")
            .replace(STYLE_BLOCK_REGEX, " ")
        val declaredIds = LinkedHashSet<String>()
        for (match in HTML_ID_ATTR_REGEX.findAll(htmlWithoutBlocks)) {
            val id = (match.groupValues[1].ifEmpty { match.groupValues[2] }).trim()
            if (id.isNotEmpty()) declaredIds += id
        }

        val dynamicIds = LinkedHashSet<String>()
        for (match in JS_PROP_ID_REGEX.findAll(combinedJs)) {
            val id = match.groupValues[1].trim()
            if (id.isNotEmpty()) dynamicIds += id
        }
        for (match in JS_ATTR_ID_REGEX.findAll(combinedJs)) {
            val id = match.groupValues[1].trim()
            if (id.isNotEmpty()) dynamicIds += id
        }
        for (match in JS_SET_ATTR_ID_REGEX.findAll(combinedJs)) {
            val id = match.groupValues[1].trim()
            if (id.isNotEmpty()) dynamicIds += id
        }

        val referencedIds = LinkedHashSet<String>()
        for (match in JS_GET_BY_ID_REGEX.findAll(combinedJs)) {
            val id = match.groupValues[1].trim()
            if (id.isNotEmpty()) referencedIds += id
        }
        for (match in JS_QUERY_HASH_REGEX.findAll(combinedJs)) {
            val id = match.groupValues[1].trim()
            if (id.isNotEmpty()) referencedIds += id
        }
        for (match in NANOKIT_DOM_ID_REGEX.findAll(strippedJsForNetworkCheck)) {
            val id = match.groupValues[1].trim()
            if (id.isNotEmpty()) referencedIds += id
        }

        val missingIds = referencedIds - declaredIds - dynamicIds
        if (missingIds.isNotEmpty()) {
            val declaredLabel = if (declaredIds.isEmpty()) "(none)" else declaredIds.sorted().joinToString(", ")
            errors += "JavaScript references missing DOM id(s): ${missingIds.sorted().joinToString(", ")}. Declared HTML ids: $declaredLabel."
        }

        if (strippedJsForNetworkCheck.isNotBlank()) {
            val dataActionPairs = LinkedHashSet<Pair<String, String>>()
            for (match in HTML_DATA_ACTION_ATTR_REGEX.findAll(htmlWithoutBlocks)) {
                val attr = match.groupValues[1].lowercase()
                val rawVal = (match.groupValues[2].ifEmpty { match.groupValues[3] }).trim()
                if (rawVal.isNotEmpty() && rawVal.lowercase() in DATA_ACTION_WORDS) {
                    dataActionPairs += attr to rawVal
                }
            }
            if (dataActionPairs.isNotEmpty()) {
                val hasCaseFold = CASE_FOLD_JS_REGEX.containsMatchIn(strippedJsForNetworkCheck)
                val attrReadCache = HashMap<String, Boolean>()
                for ((attr, rawVal) in dataActionPairs) {
                    val attrRead = attrReadCache.getOrPut(attr) {
                        val escAttr = Regex.escape(attr)
                        Regex(
                            "\\bdataset\\s*(?:\\.\\s*$escAttr\\b|\\[\\s*[\"']$escAttr[\"']\\s*\\])|" +
                                "\\bgetAttribute\\s*\\(\\s*[\"']data-$escAttr[\"']\\s*\\)",
                            RegexOption.IGNORE_CASE,
                        ).containsMatchIn(strippedJsForNetworkCheck)
                    }
                    if (!attrRead) continue
                    val escVal = Regex.escape(rawVal)
                    val regexOptions = if (hasCaseFold) setOf(RegexOption.IGNORE_CASE) else emptySet()
                    val handledRegex = Regex(
                        "[\"']$escVal[\"']|(?<![.\\w$])$escVal\\s*[:(]",
                        regexOptions,
                    )
                    if (!handledRegex.containsMatchIn(strippedJsForNetworkCheck)) {
                        errors += "HTML defines data-$attr=\"$rawVal\" on a control, but <script> reads data-$attr without ever handling \"$rawVal\" (ensure HTML data-$attr values match the exact values checked in JavaScript)."
                    }
                }
            }
        }

        if (title == fallbackTitle && !TITLE_TAG_REGEX.containsMatchIn(html)) {
            warnings += "No <title> tag found; using fallback title."
        }

        return MiniAppValidationResult(
            ok = errors.isEmpty(),
            html = html,
            title = title,
            errors = errors,
            warnings = warnings,
            declaredIds = declaredIds.toSet(),
        )
    }

    /** Injects strict offline CSP and host Material 3 CSS variables into the HTML document. */
    fun wrapForSandbox(rawHtml: String, theme: MiniAppThemeColors): String {
        val colorScheme = if (theme.isDark) "dark" else "light"
        val headInjection = buildString {
            append("\n<meta charset=\"utf-8\">")
            append("\n<meta name=\"viewport\" content=\"width=device-width, initial-scale=1, maximum-scale=1, user-scalable=no\">")
            append("\n<meta http-equiv=\"Content-Security-Policy\" content=\"").append(SANDBOX_CSP).append("\">")
            append("\n<style id=\"nanochat-base-theme\">\n")
            append(":root {\n")
            append("  color-scheme: ").append(colorScheme).append(";\n")
            append("  --bg: ").append(theme.backgroundHex).append(";\n")
            append("  --surface: ").append(theme.surfaceHex).append(";\n")
            append("  --surface-high: ").append(theme.surfaceHighHex).append(";\n")
            append("  --text: ").append(theme.onSurfaceHex).append(";\n")
            append("  --muted: ").append(theme.onSurfaceVariantHex).append(";\n")
            append("  --accent: ").append(theme.primaryHex).append(";\n")
            append("  --accent-fg: ").append(theme.onPrimaryHex).append(";\n")
            append("  --border: ").append(theme.outlineHex).append(";\n")
            append("  --error: ").append(theme.errorHex).append(";\n")
            append("}\n")
            append("* { box-sizing: border-box; }\n")
            append("html, body { margin: 0; padding: 0; background: var(--bg); color: var(--text); ")
            append("font-family: system-ui, -apple-system, Roboto, sans-serif; overflow-x: hidden; -webkit-text-size-adjust: 100%; }\n")
            append("body { padding: 12px; line-height: 1.4; }\n")
            append("input[type=\"range\"] { accent-color: var(--accent); width: 100%; touch-action: none; }\n")
            append("canvas { touch-action: none; max-width: 100%; }\n")
            append("button { touch-action: manipulation; user-select: none; -webkit-user-select: none; -webkit-touch-callout: none; }\n")
            append("button, input, select, textarea { font: inherit; }\n")
            append(MiniAppRuntimeLib.UTILITY_CSS).append('\n')
            append("</style>\n")
            append("<script id=\"nanochat-shim\">").append(MiniAppRuntimeLib.STORAGE_AND_ERROR_SHIM_JS).append("</script>\n")
            append("<script id=\"nanochat-nanokit\">").append(MiniAppRuntimeLib.NANOKIT_JS).append("</script>\n")
        }

        val headMatch = HEAD_OPEN_REGEX.find(rawHtml)
        if (headMatch != null) {
            val insertAt = headMatch.range.last + 1
            return rawHtml.substring(0, insertAt) + headInjection + rawHtml.substring(insertAt)
        }

        val htmlMatch = HTML_OPEN_REGEX.find(rawHtml)
        if (htmlMatch != null) {
            val insertAt = htmlMatch.range.last + 1
            return rawHtml.substring(0, insertAt) + "<head>$headInjection</head>" + rawHtml.substring(insertAt)
        }

        return "<!DOCTYPE html><html><head>$headInjection</head><body>$rawHtml</body></html>"
    }

    /** Wraps [rawHtml] with standalone CSS/JS only when `NanoKit` or `.nk-*` classes are used. */
    fun makeStandaloneExport(rawHtml: String): String = MiniAppRuntimeLib.makeStandaloneExport(rawHtml)

    /**
     * Returns true when [afterHtml] differs from [beforeHtml] outside JS/CSS/HTML comments and whitespace.
     */
    fun hasExecutableChange(beforeHtml: String, afterHtml: String): Boolean {
        val beforeNorm = WHITESPACE_RUN_REGEX.replace(stripAllComments(beforeHtml), " ").trim()
        val afterNorm = WHITESPACE_RUN_REGEX.replace(stripAllComments(afterHtml), " ").trim()
        return beforeNorm != afterNorm
    }

    /**
     * Produces a concise diff summary of non-comment added/removed executable lines between [beforeHtml] and [afterHtml].
     */
    fun summarizeEditDiff(beforeHtml: String, afterHtml: String, maxChars: Int = 900): String {
        val beforeLines = extractCleanLines(beforeHtml)
        val afterLines = extractCleanLines(afterHtml)

        val beforeRemaining = HashMap<String, Int>()
        for (line in beforeLines) {
            beforeRemaining[line] = (beforeRemaining[line] ?: 0) + 1
        }
        val afterRemaining = HashMap<String, Int>()
        for (line in afterLines) {
            afterRemaining[line] = (afterRemaining[line] ?: 0) + 1
        }

        val removed = mutableListOf<String>()
        for (line in beforeLines) {
            val left = afterRemaining[line] ?: 0
            if (left > 0) {
                afterRemaining[line] = left - 1
            } else {
                removed += line
            }
        }
        val added = mutableListOf<String>()
        for (line in afterLines) {
            val left = beforeRemaining[line] ?: 0
            if (left > 0) {
                beforeRemaining[line] = left - 1
            } else {
                added += line
            }
        }

        if (added.isEmpty() && removed.isEmpty()) {
            return "Changed executable lines: reordered/reformatted only (+0 / -0)".take(maxChars)
        }

        val sb = StringBuilder("Changed executable lines: +${added.size} / -${removed.size}")
        fun appendLineWithinBudget(prefix: String, line: String) {
            val formatted = "\n$prefix ${line.take(110)}"
            if (sb.length + formatted.length <= maxChars) {
                sb.append(formatted)
            }
        }
        for (line in removed.take(8)) appendLineWithinBudget("-", line)
        for (line in added.take(8)) appendLineWithinBudget("+", line)
        return sb.toString()
    }

    private fun extractCleanLines(html: String): List<String> =
        stripAllComments(html)
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    private fun stripAllComments(html: String): String {
        val out = StringBuilder(html.length)
        var cursor = 0
        val spans = (SCRIPT_BLOCK_REGEX.findAll(html).map { it to true } +
            STYLE_BLOCK_REGEX.findAll(html).map { it to false })
            .sortedBy { it.first.range.first }
        for ((m, isScript) in spans) {
            if (m.range.first < cursor) continue
            out.append(HTML_COMMENT_REGEX.replace(html.substring(cursor, m.range.first), ""))
            val openEnd = m.value.indexOf('>') + 1
            val closeStart = m.value.lastIndexOf('<')
            val openTag = m.value.substring(0, openEnd)
            val closeTag = m.value.substring(closeStart)
            val cleanedBody = if (isScript) {
                stripJsComments(m.groupValues[1])
            } else {
                CSS_COMMENT_REGEX.replace(m.groupValues[1], " ")
            }
            out.append(openTag).append(cleanedBody).append(closeTag)
            cursor = m.range.last + 1
        }
        if (cursor < html.length) {
            out.append(HTML_COMMENT_REGEX.replace(html.substring(cursor), ""))
        }
        return out.toString()
    }

    /**
     * Compacts large HTML documents for model prompts by collapsing `<style>` blocks first
     * so markup and bottom `<script>` logic remain intact; if still over [maxChars], keeps
     * head markup and trailing `<script>` tail rather than truncating mid-script.
     */
    fun compactForPrompt(html: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (html.length <= maxChars) return html
        val collapsedCss = STYLE_BLOCK_REGEX.replace(html) { m ->
            "<style>/* CSS omitted (${m.value.length} chars) */</style>"
        }
        if (collapsedCss.length <= maxChars) return collapsedCss
        val marker = "\n<!-- ... omitted ... -->\n"
        if (maxChars <= marker.length + 16) return collapsedCss.take(maxChars)
        val headLen = (maxChars * 0.35).toInt().coerceAtMost(collapsedCss.length)
        val maxTailAllowed = (maxChars - headLen - marker.length).coerceAtLeast(0)
        val tailLen = minOf((maxChars * 0.60).toInt(), maxTailAllowed, collapsedCss.length - headLen)
        val head = collapsedCss.substring(0, headLen).trimEnd()
        val tail = if (tailLen > 0) {
            collapsedCss.substring(collapsedCss.length - tailLen).trimStart()
        } else {
            ""
        }
        return if (tail.isEmpty()) head else "$head$marker$tail"
    }

    /** Strips any fenced or bare HTML document dumps leaked into synthesizer prose. */
    fun stripLeakedHtmlBlocks(text: String): String {
        if (text.isBlank()) return ""
        var cleaned = HTML_FENCE_REGEX.replace(text, "")
        cleaned = UNCLOSED_HTML_FENCE_ANY_REGEX.replace(cleaned, "")
        cleaned = BARE_HTML_DOC_REGEX.replace(cleaned, "")
        return cleaned
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
    }

    /** Lightweight JS lexer verifying bracket, string, comment, and template literal balance. */
    internal fun checkJsBracketBalance(js: String): String? {
        if (js.isBlank()) return null
        val stack = ArrayDeque<FrameKind>()
        var inSingle = false
        var inDouble = false
        var inLineComment = false
        var inBlockComment = false
        var inTemplate = false
        var canPrecedeRegex = true

        var i = 0
        val n = js.length
        while (i < n) {
            val ch = js[i]

            if (inLineComment) {
                if (ch == '\n' || ch == '\r') inLineComment = false
                i++
                continue
            }

            if (inBlockComment) {
                if (ch == '*' && i + 1 < n && js[i + 1] == '/') {
                    inBlockComment = false
                    i += 2
                } else {
                    i++
                }
                continue
            }

            if (inSingle) {
                if (ch == '\\') {
                    i += 2
                } else {
                    if (ch == '\'') {
                        inSingle = false
                        canPrecedeRegex = false
                    }
                    i++
                }
                continue
            }

            if (inDouble) {
                if (ch == '\\') {
                    i += 2
                } else {
                    if (ch == '"') {
                        inDouble = false
                        canPrecedeRegex = false
                    }
                    i++
                }
                continue
            }

            if (inTemplate) {
                if (ch == '\\') {
                    i += 2
                } else if (ch == '`') {
                    inTemplate = false
                    canPrecedeRegex = false
                    i++
                } else if (ch == '$' && i + 1 < n && js[i + 1] == '{') {
                    stack.addLast(FrameKind.TEMPLATE_EXPR)
                    inTemplate = false
                    canPrecedeRegex = true
                    i += 2
                } else {
                    i++
                }
                continue
            }

            if (ch.isWhitespace()) {
                i++
                continue
            }

            if (ch == '/' && i + 1 < n) {
                val next = js[i + 1]
                if (next == '/') {
                    inLineComment = true
                    i += 2
                    continue
                }
                if (next == '*') {
                    inBlockComment = true
                    i += 2
                    continue
                }
            }

            if (ch == '/' && canPrecedeRegex) {
                val regexEnd = findRegexEndOnSameLine(js, i)
                if (regexEnd != null) {
                    var j = regexEnd + 1
                    while (j < n && js[j].isLetter()) j++
                    canPrecedeRegex = false
                    i = j
                    continue
                }
            }

            when (ch) {
                '\'' -> {
                    inSingle = true
                    i++
                }
                '"' -> {
                    inDouble = true
                    i++
                }
                '`' -> {
                    inTemplate = true
                    i++
                }
                '(' -> {
                    stack.addLast(FrameKind.PAREN)
                    canPrecedeRegex = true
                    i++
                }
                '[' -> {
                    stack.addLast(FrameKind.BRACKET)
                    canPrecedeRegex = true
                    i++
                }
                '{' -> {
                    stack.addLast(FrameKind.BRACE)
                    canPrecedeRegex = true
                    i++
                }
                ')' -> {
                    if (stack.removeLastOrNull() != FrameKind.PAREN) {
                        return "Unexpected closing ')' in script."
                    }
                    canPrecedeRegex = false
                    i++
                }
                ']' -> {
                    if (stack.removeLastOrNull() != FrameKind.BRACKET) {
                        return "Unexpected closing ']' in script."
                    }
                    canPrecedeRegex = false
                    i++
                }
                '}' -> {
                    when (stack.removeLastOrNull()) {
                        FrameKind.BRACE -> {
                            canPrecedeRegex = true
                            i++
                        }
                        FrameKind.TEMPLATE_EXPR -> {
                            inTemplate = true
                            i++
                        }
                        else -> return "Unexpected closing '}' in script."
                    }
                }
                else -> {
                    if (isIdentStartOrDigit(ch)) {
                        val start = i
                        while (i < n && isIdentPart(js[i])) i++
                        val word = js.substring(start, i)
                        canPrecedeRegex = word in REGEX_PRECEDING_KEYWORDS
                    } else {
                        canPrecedeRegex = ch in REGEX_PRECEDING_CHARS
                        i++
                    }
                }
            }
        }

        if (inSingle || inDouble) return "Unclosed string literal in script."
        if (inTemplate) return "Unclosed template literal in script."
        if (inBlockComment) return "Unclosed block comment in script."
        return when (stack.lastOrNull()) {
            FrameKind.PAREN -> "Unclosed '(' in script."
            FrameKind.BRACKET -> "Unclosed '[' in script."
            FrameKind.BRACE -> "Unclosed '{' in script."
            FrameKind.TEMPLATE_EXPR -> "Unclosed template expression '\${' in script."
            null -> null
        }
    }

    private fun findRegexEndOnSameLine(js: String, startSlashIdx: Int): Int? {
        var inCharClass = false
        var j = startSlashIdx + 1
        val n = js.length
        while (j < n) {
            val ch = js[j]
            if (ch == '\n' || ch == '\r') return null
            if (ch == '\\') {
                j += 2
                continue
            }
            if (ch == '[' && !inCharClass) {
                inCharClass = true
            } else if (ch == ']' && inCharClass) {
                inCharClass = false
            } else if (ch == '/' && !inCharClass) {
                return j
            }
            j++
        }
        return null
    }

    private fun stripJsComments(js: String): String {
        val sb = StringBuilder(js.length)
        var inSingle = false
        var inDouble = false
        var inTemplate = false
        var inLineComment = false
        var inBlockComment = false
        var i = 0
        val n = js.length
        while (i < n) {
            val ch = js[i]
            if (inLineComment) {
                if (ch == '\n' || ch == '\r') {
                    inLineComment = false
                    sb.append(ch)
                }
                i++
                continue
            }
            if (inBlockComment) {
                if (ch == '*' && i + 1 < n && js[i + 1] == '/') {
                    inBlockComment = false
                    sb.append(' ')
                    i += 2
                } else {
                    i++
                }
                continue
            }
            if (inSingle || inDouble || inTemplate) {
                sb.append(ch)
                if (ch == '\\' && i + 1 < n) {
                    sb.append(js[i + 1])
                    i += 2
                    continue
                }
                when {
                    inSingle && ch == '\'' -> inSingle = false
                    inDouble && ch == '"' -> inDouble = false
                    inTemplate && ch == '`' -> inTemplate = false
                }
                i++
                continue
            }
            if (ch == '/' && i + 1 < n) {
                if (js[i + 1] == '/') {
                    inLineComment = true
                    i += 2
                    continue
                }
                if (js[i + 1] == '*') {
                    inBlockComment = true
                    i += 2
                    continue
                }
            }
            when (ch) {
                '\'' -> inSingle = true
                '"' -> inDouble = true
                '`' -> inTemplate = true
            }
            sb.append(ch)
            i++
        }
        return sb.toString()
    }

    private data class NanoKitControlsCall(
        val args: List<String>,
        val assignedVar: String?,
    )

    private class JsScanState {
        val stack = ArrayDeque<FrameKind>()
        var inSingle = false
        var inDouble = false
        var inTemplate = false
        var canPrecedeRegex = true
    }

    private fun advanceIfInsideLiteralOrRegex(js: String, i: Int, state: JsScanState): Int? {
        val n = js.length
        val ch = js[i]
        if (state.inSingle) {
            if (ch == '\\') return i + 2
            if (ch == '\'') {
                state.inSingle = false
                state.canPrecedeRegex = false
            }
            return i + 1
        }
        if (state.inDouble) {
            if (ch == '\\') return i + 2
            if (ch == '"') {
                state.inDouble = false
                state.canPrecedeRegex = false
            }
            return i + 1
        }
        if (state.inTemplate) {
            if (ch == '\\') return i + 2
            if (ch == '`') {
                state.inTemplate = false
                state.canPrecedeRegex = false
                return i + 1
            }
            if (ch == '$' && i + 1 < n && js[i + 1] == '{') {
                state.stack.addLast(FrameKind.TEMPLATE_EXPR)
                state.inTemplate = false
                state.canPrecedeRegex = true
                return i + 2
            }
            return i + 1
        }
        if (ch.isWhitespace()) return i + 1
        if (ch == '/' && state.canPrecedeRegex) {
            val regexEnd = findRegexEndOnSameLine(js, i)
            if (regexEnd != null) {
                var j = regexEnd + 1
                while (j < n && js[j].isLetter()) j++
                state.canPrecedeRegex = false
                return j
            }
        }
        return null
    }

    private fun findNanoKitControlsCalls(js: String): List<NanoKitControlsCall> {
        if (js.isBlank() || !js.contains("NanoKit")) return emptyList()
        val calls = mutableListOf<NanoKitControlsCall>()
        val state = JsScanState()
        var i = 0
        val n = js.length

        while (i < n) {
            val skipped = advanceIfInsideLiteralOrRegex(js, i, state)
            if (skipped != null) {
                i = skipped
                continue
            }
            val ch = js[i]
            when (ch) {
                '\'' -> {
                    state.inSingle = true
                    i++
                }
                '"' -> {
                    state.inDouble = true
                    i++
                }
                '`' -> {
                    state.inTemplate = true
                    i++
                }
                '(' -> {
                    state.stack.addLast(FrameKind.PAREN)
                    state.canPrecedeRegex = true
                    i++
                }
                '[' -> {
                    state.stack.addLast(FrameKind.BRACKET)
                    state.canPrecedeRegex = true
                    i++
                }
                '{' -> {
                    state.stack.addLast(FrameKind.BRACE)
                    state.canPrecedeRegex = true
                    i++
                }
                ')', ']' -> {
                    state.stack.removeLastOrNull()
                    state.canPrecedeRegex = false
                    i++
                }
                '}' -> {
                    if (state.stack.removeLastOrNull() == FrameKind.TEMPLATE_EXPR) {
                        state.inTemplate = true
                    } else {
                        state.canPrecedeRegex = true
                    }
                    i++
                }
                else -> {
                    if (isIdentStartOrDigit(ch)) {
                        val start = i
                        while (i < n && isIdentPart(js[i])) i++
                        val word = js.substring(start, i)
                        if (word == "NanoKit") {
                            extractNanoKitControlsArgs(js, i)?.let { args ->
                                val assignedVar = CONTROLS_ASSIGN_PREFIX_REGEX
                                    .find(js.substring(0, start))
                                    ?.groupValues
                                    ?.get(1)
                                calls += NanoKitControlsCall(args = args, assignedVar = assignedVar)
                            }
                        }
                        state.canPrecedeRegex = word in REGEX_PRECEDING_KEYWORDS
                    } else {
                        state.canPrecedeRegex = ch in REGEX_PRECEDING_CHARS
                        i++
                    }
                }
            }
        }
        return calls
    }

    private fun extractNanoKitControlsArgs(js: String, afterNanoKitIdx: Int): List<String>? {
        val n = js.length
        var p = afterNanoKitIdx
        while (p < n && js[p].isWhitespace()) p++
        if (p >= n || js[p] != '.') return null
        p++
        while (p < n && js[p].isWhitespace()) p++
        val memberStart = p
        while (p < n && isIdentPart(js[p])) p++
        if (js.substring(memberStart, p) != "controls") return null
        while (p < n && js[p].isWhitespace()) p++
        if (p >= n || js[p] != '(') return null
        return parseCallArguments(js, p)?.first
    }

    private fun parseCallArguments(js: String, openParenIdx: Int): Pair<List<String>, Int>? {
        val state = JsScanState()
        val args = mutableListOf<String>()
        var argStart = openParenIdx + 1
        var i = openParenIdx + 1
        val n = js.length

        while (i < n) {
            val skipped = advanceIfInsideLiteralOrRegex(js, i, state)
            if (skipped != null) {
                i = skipped
                continue
            }
            when (val ch = js[i]) {
                '\'' -> {
                    state.inSingle = true
                    i++
                }
                '"' -> {
                    state.inDouble = true
                    i++
                }
                '`' -> {
                    state.inTemplate = true
                    i++
                }
                '(' -> {
                    state.stack.addLast(FrameKind.PAREN)
                    state.canPrecedeRegex = true
                    i++
                }
                '[' -> {
                    state.stack.addLast(FrameKind.BRACKET)
                    state.canPrecedeRegex = true
                    i++
                }
                '{' -> {
                    state.stack.addLast(FrameKind.BRACE)
                    state.canPrecedeRegex = true
                    i++
                }
                ')' -> {
                    if (state.stack.isEmpty()) {
                        val lastArg = js.substring(argStart, i).trim()
                        if (lastArg.isNotEmpty()) args += lastArg
                        return args to i
                    }
                    if (state.stack.removeLastOrNull() != FrameKind.PAREN) return null
                    state.canPrecedeRegex = false
                    i++
                }
                ']' -> {
                    if (state.stack.removeLastOrNull() != FrameKind.BRACKET) return null
                    state.canPrecedeRegex = false
                    i++
                }
                '}' -> {
                    when (state.stack.removeLastOrNull()) {
                        FrameKind.BRACE -> state.canPrecedeRegex = true
                        FrameKind.TEMPLATE_EXPR -> state.inTemplate = true
                        else -> return null
                    }
                    i++
                }
                ',' -> {
                    if (state.stack.isEmpty()) {
                        val arg = js.substring(argStart, i).trim()
                        if (arg.isNotEmpty()) args += arg
                        argStart = i + 1
                    }
                    state.canPrecedeRegex = true
                    i++
                }
                else -> {
                    if (isIdentStartOrDigit(ch)) {
                        val start = i
                        while (i < n && isIdentPart(js[i])) i++
                        val word = js.substring(start, i)
                        state.canPrecedeRegex = word in REGEX_PRECEDING_KEYWORDS
                    } else {
                        state.canPrecedeRegex = ch in REGEX_PRECEDING_CHARS
                        i++
                    }
                }
            }
        }
        return null
    }

    private fun isIdentStartOrDigit(ch: Char): Boolean =
        ch.isLetterOrDigit() || ch == '_' || ch == '$'

    private fun isIdentPart(ch: Char): Boolean =
        ch.isLetterOrDigit() || ch == '_' || ch == '$'
}
