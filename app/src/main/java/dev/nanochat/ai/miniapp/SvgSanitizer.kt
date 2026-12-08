package dev.nanochat.ai.miniapp

import java.util.Locale

/** Result of extracting and sanitizing an SVG graphic for safe offline rendering. */
data class SvgValidationResult(
    val ok: Boolean,
    val svg: String,
    val title: String,
    val error: String? = null,
)

/**
 * Pure-Kotlin SVG extractor, XSS sanitizer, title parser, and offline CSP/theme document wrapper.
 */
object SvgSanitizer {
    const val MAX_SVG_CHARS = 65_536
    const val SVG_CSP =
        "default-src 'none'; style-src 'unsafe-inline'; img-src data:; script-src 'none';"

    private val SVG_OPEN_REGEX = Regex("<svg\\b", RegexOption.IGNORE_CASE)
    private val SVG_BLOCK_REGEX = Regex("<svg\\b[\\s\\S]*?</svg\\s*>", RegexOption.IGNORE_CASE)

    private val SELF_CLOSING_DANGEROUS_TAG_REGEX = Regex(
        "<(?:script|foreignObject|iframe|object)\\b[^>]*/>",
        RegexOption.IGNORE_CASE,
    )
    private val SCRIPT_BLOCK_REGEX = Regex(
        "<script\\b[\\s\\S]*?</script\\s*>",
        RegexOption.IGNORE_CASE,
    )
    private val FOREIGN_OBJECT_BLOCK_REGEX = Regex(
        "<foreignObject\\b[\\s\\S]*?</foreignObject\\s*>",
        RegexOption.IGNORE_CASE,
    )
    private val IFRAME_BLOCK_REGEX = Regex(
        "<iframe\\b[\\s\\S]*?</iframe\\s*>",
        RegexOption.IGNORE_CASE,
    )
    private val OBJECT_BLOCK_REGEX = Regex(
        "<object\\b[\\s\\S]*?</object\\s*>",
        RegexOption.IGNORE_CASE,
    )
    private val EMBED_TAG_REGEX = Regex(
        "<embed\\b[^>]*/?>",
        RegexOption.IGNORE_CASE,
    )
    private val STRAY_DANGEROUS_OPEN_REGEX = Regex(
        "<(?:script|foreignObject|iframe|object)\\b[^>]*>",
        RegexOption.IGNORE_CASE,
    )

    private val ON_EVENT_ATTR_REGEX = Regex(
        "\\s+on[a-zA-Z0-9_-]+\\s*=\\s*(?:\"[^\"]*\"|'[^']*'|(?:[^\\s>/]|/(?!>))+)",
        RegexOption.IGNORE_CASE,
    )
    private val DANGEROUS_HREF_ATTR_REGEX = Regex(
        "\\s+(?:xlink:)?href\\s*=\\s*(?:\"[\\s]*(?:https?:|//|javascript:|vbscript:|data:text/html)[^\"]*\"|'[\\s]*(?:https?:|//|javascript:|vbscript:|data:text/html)[^']*')",
        RegexOption.IGNORE_CASE,
    )

    private val TITLE_TAG_REGEX = Regex("<title(?:\\s[^>]*)?>([\\s\\S]*?)</title\\s*>", RegexOption.IGNORE_CASE)
    private val STRIP_TAGS_REGEX = Regex("<[^>]+>")
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val SVG_EXT_REGEX = Regex("\\.svg$", RegexOption.IGNORE_CASE)

    /** Extracts the first complete `<svg>...</svg>` block and strips dangerous elements/attributes. */
    fun sanitize(rawSvg: String, fallbackTitle: String = "Chart"): SvgValidationResult {
        val blockMatch = SVG_BLOCK_REGEX.find(rawSvg)
        if (blockMatch == null) {
            val error = if (SVG_OPEN_REGEX.containsMatchIn(rawSvg)) {
                "SVG appears truncated (missing </svg>)."
            } else {
                "No valid <svg> document found."
            }
            return SvgValidationResult(
                ok = false,
                svg = "",
                title = fallbackTitle,
                error = error,
            )
        }

        val extracted = blockMatch.value
        if (extracted.length > MAX_SVG_CHARS) {
            return SvgValidationResult(
                ok = false,
                svg = "",
                title = fallbackTitle,
                error = "SVG exceeds maximum size of $MAX_SVG_CHARS characters.",
            )
        }

        var cleanSvg = extracted
        var pass = 0
        while (pass < 10) {
            pass++
            val updated = cleanSvg
                .replace(SELF_CLOSING_DANGEROUS_TAG_REGEX, "")
                .replace(SCRIPT_BLOCK_REGEX, "")
                .replace(FOREIGN_OBJECT_BLOCK_REGEX, "")
                .replace(IFRAME_BLOCK_REGEX, "")
                .replace(OBJECT_BLOCK_REGEX, "")
                .replace(EMBED_TAG_REGEX, "")
                .replace(STRAY_DANGEROUS_OPEN_REGEX, "")
                .replace(ON_EVENT_ATTR_REGEX, "")
                .replace(DANGEROUS_HREF_ATTR_REGEX, "")
            if (updated == cleanSvg) break
            cleanSvg = updated
        }

        val title = extractTitle(cleanSvg, fallbackTitle)
        return SvgValidationResult(
            ok = true,
            svg = cleanSvg,
            title = title,
        )
    }

    /** Derives a human-readable chart title from an `.svg` filename. */
    fun titleFromFilename(filename: String): String {
        val base = filename
            .trim()
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .replace(SVG_EXT_REGEX, "")
            .replace('_', ' ')
            .replace('-', ' ')
            .replace(WHITESPACE_REGEX, " ")
            .trim()
        if (base.isEmpty()) return "Chart"
        return base.split(' ').joinToString(" ") { word ->
            word.replaceFirstChar { ch ->
                if (ch.isLowerCase()) ch.titlecase(Locale.ROOT) else ch.toString()
            }
        }
    }

    /** Wraps a sanitized SVG in an offline, script-free HTML document styled with host theme colors. */
    fun wrapSvgDocument(sanitizedSvg: String, theme: MiniAppThemeColors): String {
        val colorScheme = if (theme.isDark) "dark" else "light"
        return buildString {
            append("<!DOCTYPE html><html><head>")
            append("\n<meta charset=\"utf-8\">")
            append("\n<meta name=\"viewport\" content=\"width=device-width, initial-scale=1, maximum-scale=1\">")
            append("\n<meta http-equiv=\"Content-Security-Policy\" content=\"").append(SVG_CSP).append("\">")
            append("\n<style id=\"nanochat-svg-theme\">\n")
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
            append("body { margin: 0; padding: 12px; background: var(--bg); color: var(--text); ")
            append("font-family: system-ui, -apple-system, Roboto, sans-serif; display: flex; justify-content: center; }\n")
            append("svg { max-width: 100%; height: auto; display: block; }\n")
            append("</style>\n")
            append("</head><body>")
            append(sanitizedSvg)
            append("</body></html>")
        }
    }

    private fun extractTitle(sanitizedSvg: String, fallbackTitle: String): String {
        val rawTitle = TITLE_TAG_REGEX.find(sanitizedSvg)?.groupValues?.get(1) ?: return fallbackTitle
        val cleaned = rawTitle
            .replace(STRIP_TAGS_REGEX, " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
        return cleaned.take(60).trim().ifEmpty { fallbackTitle }
    }
}
