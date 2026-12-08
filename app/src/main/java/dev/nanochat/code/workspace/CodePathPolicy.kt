package dev.nanochat.code.workspace

import java.util.Locale

/**
 * Pure-Kotlin path normalization, ignore rules, and text/binary classification
 * shared by managed in-app workspaces, SAF folders, and sandbox tools.
 */
object CodePathPolicy {
    const val MAX_PATH_CHARS = 240
    const val MAX_TEXT_FILE_BYTES = 256 * 1024
    const val MAX_ZIP_UNCOMPRESSED_BYTES = 32L * 1024L * 1024L

    val DEFAULT_IGNORED_DIRS: Set<String> = setOf(
        ".git",
        ".gradle",
        "build",
        "node_modules",
        "__pycache__",
        ".idea",
        ".venv",
        "venv",
        "dist",
        "out",
        ".next",
    )

    private val BINARY_EXTENSIONS: Set<String> = setOf(
        "png", "jpg", "jpeg", "gif", "webp", "bmp", "ico", "heic", "avif",
        "mp3", "wav", "ogg", "m4a", "aac", "flac", "mp4", "webm", "mov", "mkv",
        "zip", "gz", "tar", "7z", "rar", "jar", "aar", "apk", "aab", "dex", "so",
        "class", "o", "a", "dll", "exe", "dylib", "wasm", "ttf", "otf", "woff", "woff2",
        "pdf", "db", "sqlite", "sqlite3", "bin",
    )

    /**
     * Normalizes a workspace-relative path using forward slashes and rejects traversal,
     * absolute paths, control/null characters, and (when [allowHidden] is false) dot-segments.
     */
    fun normalizeRelativePath(raw: String, allowHidden: Boolean = false): String? {
        val trimmed = raw.trim().replace('\\', '/')
        if (trimmed.isEmpty() || trimmed.length > MAX_PATH_CHARS) return null
        if ('\u0000' in trimmed) return null
        if (trimmed.startsWith("/") || trimmed.endsWith("/")) return null
        if (trimmed.length >= 2 && trimmed[1] == ':' && trimmed[0].isLetter()) return null

        val segments = trimmed.split('/')
        if (segments.isEmpty()) return null
        for (seg in segments) {
            if (seg.isEmpty() || seg == "." || seg == "..") return null
            if (seg.any { it.isISOControl() }) return null
            if (!allowHidden && seg.startsWith(".")) return null
        }
        return segments.joinToString("/")
    }

    /** Normalizes an optional directory prefix (empty string means workspace root). */
    fun normalizePrefix(raw: String): String? {
        val clean = raw.trim().replace('\\', '/').trim('/')
        if (clean.isEmpty()) return ""
        return normalizeRelativePath(clean, allowHidden = true)
    }

    fun hasIgnoredSegment(path: String): Boolean {
        val normalized = path.replace('\\', '/')
        return normalized.split('/').any { it in DEFAULT_IGNORED_DIRS }
    }

    fun isLikelyBinary(path: String, sampleBytes: ByteArray? = null): Boolean {
        val ext = path.substringAfterLast('/', path)
            .substringAfterLast('.', "")
            .lowercase(Locale.ROOT)
        if (ext in BINARY_EXTENSIONS) return true
        if (sampleBytes != null) {
            val checkLen = minOf(sampleBytes.size, 4096)
            for (i in 0 until checkLen) {
                if (sampleBytes[i].toInt() == 0) return true
            }
        }
        return false
    }

    /** Converts a glob pattern such as recursive extension or filename globs to a Kotlin [Regex]. */
    fun globToRegex(pattern: String): Regex {
        val clean = pattern.trim().replace('\\', '/').ifEmpty { "*" }
        val normalized = if ('/' !in clean && !clean.startsWith("**")) "**/$clean" else clean
        val sb = StringBuilder("^")
        var i = 0
        while (i < normalized.length) {
            val c = normalized[i]
            when {
                c == '*' && i + 1 < normalized.length && normalized[i + 1] == '*' -> {
                    val afterSlash = i + 2 < normalized.length && normalized[i + 2] == '/'
                    if (afterSlash) {
                        sb.append("(?:.*/)?")
                        i += 3
                    } else {
                        sb.append(".*")
                        i += 2
                    }
                }
                c == '*' -> {
                    sb.append("[^/]*")
                    i++
                }
                c == '?' -> {
                    sb.append("[^/]")
                    i++
                }
                c in REGEX_META_CHARS -> {
                    sb.append('\\').append(c)
                    i++
                }
                else -> {
                    sb.append(c)
                    i++
                }
            }
        }
        sb.append('$')
        return Regex(sb.toString(), RegexOption.IGNORE_CASE)
    }

    private val REGEX_META_CHARS: Set<Char> = setOf(
        '.', '+', '(', ')', '|', '^', '$', '\\', '{', '}', '[', ']',
    )
}
