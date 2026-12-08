package dev.nanochat.code.workspace

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Local in-app project workspace rooted at [rootDir].
 *
 * Every path is validated through [CodePathPolicy] and verified against canonical containment
 * inside [rootDir] so traversal segments or symlinks can never escape the workspace root.
 */
class ManagedWorkspaceBackend(
    override val workspaceId: Long,
    override val displayName: String,
    val rootDir: File,
) : CodeWorkspaceBackend {
    override val isExternalSaf: Boolean = false

    override suspend fun listFiles(
        prefix: String,
        includeIgnored: Boolean,
        maxEntries: Int,
    ): List<WorkspaceFileEntry> = withContext(Dispatchers.IO) {
        if (maxEntries <= 0) return@withContext emptyList()
        val (cleanPrefix, startDir, root) = resolveSafePrefixDir(prefix) ?: return@withContext emptyList()
        if (!includeIgnored && cleanPrefix.isNotEmpty() && CodePathPolicy.hasIgnoredSegment(cleanPrefix)) {
            return@withContext emptyList()
        }
        if (!startDir.exists() || !startDir.isDirectory) return@withContext emptyList()

        val rootPath = root.toPath()
        val results = mutableListOf<WorkspaceFileEntry>()
        val stack = ArrayDeque<File>()
        stack.addLast(startDir)

        while (stack.isNotEmpty() && results.size < maxEntries) {
            val currentDir = stack.removeLast()
            val dirCanonical = runCatching { currentDir.canonicalFile }.getOrNull() ?: continue
            if (dirCanonical != root && !dirCanonical.toPath().startsWith(rootPath)) continue

            val children = currentDir.listFiles()?.sortedBy { it.name } ?: continue
            val subDirs = mutableListOf<File>()
            for (child in children) {
                val childCanonical = runCatching { child.canonicalFile }.getOrNull() ?: continue
                if (childCanonical == root || !childCanonical.toPath().startsWith(rootPath)) continue
                val relPath = rootPath.relativize(childCanonical.toPath())
                    .toString()
                    .replace('\\', '/')
                if (relPath.isEmpty()) continue
                if (!includeIgnored && CodePathPolicy.hasIgnoredSegment(relPath)) continue

                if (child.isDirectory) {
                    subDirs.add(child)
                } else if (child.isFile) {
                    results.add(
                        WorkspaceFileEntry(
                            path = relPath,
                            isDirectory = false,
                            sizeBytes = child.length().coerceAtLeast(0L),
                            lastModified = child.lastModified().coerceAtLeast(0L),
                        ),
                    )
                    if (results.size >= maxEntries) break
                }
            }
            for (i in subDirs.indices.reversed()) {
                stack.addLast(subDirs[i])
            }
        }

        results.sortBy { it.path }
        results
    }

    override suspend fun readFile(path: String): String? = withContext(Dispatchers.IO) {
        val (rel, target) = resolveSafeFile(path, allowHidden = true) ?: return@withContext null
        if (CodePathPolicy.isLikelyBinary(rel)) return@withContext null
        if (!target.exists() || !target.isFile || !target.canRead()) return@withContext null
        val bytes = runCatching {
            target.inputStream().use { input ->
                readBoundedBytes(input, CodePathPolicy.MAX_TEXT_FILE_BYTES)
            }
        }.getOrNull() ?: return@withContext null
        if (CodePathPolicy.isLikelyBinary(rel, bytes)) return@withContext null
        String(bytes, Charsets.UTF_8)
    }

    override suspend fun writeFile(path: String, content: String) = withContext(Dispatchers.IO) {
        val (rel, target) = resolveSafeFile(path, allowHidden = false)
            ?: throw IllegalArgumentException("Invalid workspace path: $path")
        require(!CodePathPolicy.isLikelyBinary(rel)) {
            "Cannot write binary file as text: $rel"
        }
        val root = rootDir.canonicalFile
        if (!root.exists()) root.mkdirs()
        val parent = target.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val finalCanonical = target.canonicalFile
        require(finalCanonical != root && finalCanonical.toPath().startsWith(root.toPath())) {
            "Path escapes workspace root: $path"
        }
        finalCanonical.writeText(content, Charsets.UTF_8)
    }

    override suspend fun deleteFile(path: String): Boolean = withContext(Dispatchers.IO) {
        val (_, target) = resolveSafeFile(path, allowHidden = false) ?: return@withContext false
        if (!target.exists() || !target.isFile) return@withContext false
        val deleted = target.delete()
        if (deleted) {
            pruneEmptyParents(target.parentFile, rootDir.canonicalFile)
        }
        deleted
    }

    override suspend fun exists(path: String): Boolean = withContext(Dispatchers.IO) {
        val (_, target) = resolveSafeFile(path, allowHidden = true) ?: return@withContext false
        target.exists() && target.isFile
    }

    override suspend fun readAllTextFiles(
        maxFiles: Int,
        maxFileChars: Int,
    ): Map<String, String> {
        if (maxFiles <= 0 || maxFileChars <= 0) return emptyMap()
        val entries = listFiles(includeIgnored = false, maxEntries = maxOf(maxFiles * 4, 256))
        val result = LinkedHashMap<String, String>()
        for (entry in entries) {
            if (result.size >= maxFiles) break
            if (CodePathPolicy.isLikelyBinary(entry.path)) continue
            val text = readFile(entry.path) ?: continue
            result[entry.path] = if (text.length > maxFileChars) text.take(maxFileChars) else text
        }
        return result
    }

    override suspend fun findFiles(
        pattern: String,
        maxMatches: Int,
    ): List<String> {
        if (maxMatches <= 0) return emptyList()
        val regex = CodePathPolicy.globToRegex(pattern)
        val entries = listFiles(includeIgnored = false, maxEntries = MAX_ZIP_ENTRIES)
        val matches = mutableListOf<String>()
        for (entry in entries) {
            if (regex.matches(entry.path)) {
                matches.add(entry.path)
                if (matches.size >= maxMatches) break
            }
        }
        return matches
    }

    override suspend fun grepFiles(
        query: String,
        pathPrefix: String,
        isRegex: Boolean,
        maxMatches: Int,
    ): List<GrepMatch> {
        if (query.isEmpty() || maxMatches <= 0) return emptyList()
        val regex = if (isRegex) {
            runCatching { Regex(query) }.getOrNull() ?: return emptyList()
        } else {
            null
        }
        val entries = listFiles(prefix = pathPrefix, includeIgnored = false, maxEntries = 2_000)
        val matches = mutableListOf<GrepMatch>()
        for (entry in entries) {
            if (matches.size >= maxMatches) break
            if (entry.sizeBytes > CodePathPolicy.MAX_TEXT_FILE_BYTES) continue
            if (CodePathPolicy.isLikelyBinary(entry.path)) continue
            val content = readFile(entry.path) ?: continue
            collectGrepMatches(
                path = entry.path,
                content = content,
                query = query,
                regex = regex,
                maxRemaining = maxMatches - matches.size,
                out = matches,
            )
        }
        return matches
    }

    override suspend fun workspaceSummary(
        maxEntries: Int,
        maxChars: Int,
    ): String {
        val safeMaxEntries = maxEntries.coerceAtLeast(0)
        val entries = if (safeMaxEntries > 0) {
            listFiles(includeIgnored = false, maxEntries = safeMaxEntries + 1)
        } else {
            emptyList()
        }
        val hasMore = entries.size > safeMaxEntries
        val shown = if (hasMore) entries.take(safeMaxEntries) else entries
        return buildWorkspaceSummary(displayName, shown, hasMore, maxChars)
    }

    override suspend fun exportZip(): ByteArray = withContext(Dispatchers.IO) {
        val entries = listFiles(includeIgnored = false, maxEntries = MAX_ZIP_ENTRIES)
        val baos = ByteArrayOutputStream()
        var totalBytes = 0L
        ZipOutputStream(baos).use { zos ->
            val buf = ByteArray(8192)
            for (entry in entries) {
                val (rel, file) = resolveSafeFile(entry.path, allowHidden = true) ?: continue
                if (!file.exists() || !file.isFile) continue
                zos.putNextEntry(ZipEntry(rel))
                file.inputStream().use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        totalBytes += n
                        if (totalBytes > CodePathPolicy.MAX_ZIP_UNCOMPRESSED_BYTES) {
                            throw IllegalStateException(
                                "Workspace exceeds maximum ZIP export size of ${CodePathPolicy.MAX_ZIP_UNCOMPRESSED_BYTES} bytes.",
                            )
                        }
                        zos.write(buf, 0, n)
                    }
                }
                zos.closeEntry()
            }
        }
        baos.toByteArray()
    }

    override suspend fun importZip(zipBytes: ByteArray): Int = withContext(Dispatchers.IO) {
        importZipEntries(zipBytes) { relPath, content ->
            writeFile(relPath, content)
        }
    }

    private fun resolveSafeFile(rawPath: String, allowHidden: Boolean): Pair<String, File>? {
        val rel = CodePathPolicy.normalizeRelativePath(rawPath, allowHidden = allowHidden) ?: return null
        val root = rootDir.canonicalFile
        val target = File(root, rel).canonicalFile
        if (target == root || !target.toPath().startsWith(root.toPath())) return null
        return rel to target
    }

    private fun resolveSafePrefixDir(prefix: String): Triple<String, File, File>? {
        val cleanPrefix = CodePathPolicy.normalizePrefix(prefix) ?: return null
        val root = rootDir.canonicalFile
        val target = if (cleanPrefix.isEmpty()) root else File(root, cleanPrefix).canonicalFile
        if (target != root && !target.toPath().startsWith(root.toPath())) return null
        return Triple(cleanPrefix, target, root)
    }

    private fun pruneEmptyParents(startParent: File?, rootCanonical: File) {
        val rootPath = rootCanonical.toPath()
        var current = runCatching { startParent?.canonicalFile }.getOrNull()
        while (current != null && current != rootCanonical && current.toPath().startsWith(rootPath)) {
            val remaining = current.list()
            if (remaining != null && remaining.isEmpty()) {
                if (!current.delete()) break
                current = runCatching { current.parentFile?.canonicalFile }.getOrNull()
            } else {
                break
            }
        }
    }
}

internal const val MAX_ZIP_ENTRIES = 5_000
internal const val MAX_GREP_LINE_CHARS = 240

internal fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray {
    if (maxBytes <= 0) return ByteArray(0)
    val out = ByteArrayOutputStream(minOf(maxBytes, 8192))
    val buf = ByteArray(8192)
    var remaining = maxBytes
    while (remaining > 0) {
        val read = input.read(buf, 0, minOf(buf.size, remaining))
        if (read <= 0) break
        out.write(buf, 0, read)
        remaining -= read
    }
    return out.toByteArray()
}

internal fun formatByteSize(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    return when {
        safe < 1024L -> "${safe} B"
        safe < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", safe / 1024.0)
        else -> String.format(Locale.US, "%.1f MB", safe / (1024.0 * 1024.0))
    }
}

internal fun buildWorkspaceSummary(
    displayName: String,
    entries: List<WorkspaceFileEntry>,
    hasMore: Boolean,
    maxChars: Int,
): String {
    if (maxChars <= 0) return ""
    val header = if (entries.isEmpty()) {
        "Workspace \"$displayName\" is empty."
    } else {
        "Workspace \"$displayName\" (${entries.size}${if (hasMore) "+" else ""} files):"
    }
    if (entries.isEmpty()) {
        return header.take(maxChars)
    }

    val sb = StringBuilder(header)
    var truncated = false
    for (i in entries.indices) {
        val entry = entries[i]
        val line = "\n- ${entry.path} (${formatByteSize(entry.sizeBytes)})"
        val remainingCount = entries.size - i
        val truncationNotice = if (hasMore) {
            "\n... ($remainingCount+ more files omitted)"
        } else {
            "\n... ($remainingCount more files omitted)"
        }
        if (sb.length + line.length > maxChars) {
            if (sb.length + truncationNotice.length <= maxChars) {
                sb.append(truncationNotice)
            }
            truncated = true
            break
        }
        sb.append(line)
    }
    if (hasMore && !truncated) {
        val moreLine = "\n... (more files omitted)"
        if (sb.length + moreLine.length <= maxChars) {
            sb.append(moreLine)
        }
    }
    return if (sb.length <= maxChars) sb.toString() else sb.substring(0, maxChars)
}

internal fun collectGrepMatches(
    path: String,
    content: String,
    query: String,
    regex: Regex?,
    maxRemaining: Int,
    out: MutableList<GrepMatch>,
) {
    if (maxRemaining <= 0) return
    var added = 0
    content.lineSequence().forEachIndexed { idx, line ->
        if (added >= maxRemaining) return
        val matched = if (regex != null) {
            regex.containsMatchIn(line)
        } else {
            line.contains(query, ignoreCase = true)
        }
        if (matched) {
            val trimmed = line.trimEnd('\r')
            val clipped = if (trimmed.length > MAX_GREP_LINE_CHARS) {
                trimmed.take(MAX_GREP_LINE_CHARS) + "…"
            } else {
                trimmed
            }
            out.add(GrepMatch(path = path, lineNumber = idx + 1, lineText = clipped))
            added++
        }
    }
}

internal suspend fun importZipEntries(
    zipBytes: ByteArray,
    writeEntry: suspend (relPath: String, content: String) -> Unit,
): Int {
    var entryCount = 0
    var totalUncompressed = 0L
    var imported = 0
    val buf = ByteArray(8192)

    ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
        while (true) {
            val entry = zis.nextEntry ?: break
            entryCount++
            if (entryCount > MAX_ZIP_ENTRIES) {
                throw IllegalArgumentException("ZIP archive exceeds maximum entry limit ($MAX_ZIP_ENTRIES).")
            }
            val rawName = entry.name.orEmpty()
            if (entry.isDirectory) {
                val cleanDir = rawName.trim().replace('\\', '/').trimEnd('/')
                if (cleanDir.isNotEmpty() && CodePathPolicy.normalizeRelativePath(cleanDir, allowHidden = true) == null) {
                    throw IllegalArgumentException("Unsafe ZIP directory entry: $rawName")
                }
                zis.closeEntry()
                continue
            }

            // Strict Zip Slip check: reject traversal, absolute paths, drive letters, and null bytes.
            if (CodePathPolicy.normalizeRelativePath(rawName, allowHidden = true) == null) {
                throw IllegalArgumentException("Unsafe ZIP entry path: $rawName")
            }

            val relPath = CodePathPolicy.normalizeRelativePath(rawName, allowHidden = false)
            val skipImport = relPath == null || CodePathPolicy.hasIgnoredSegment(relPath)

            val entryOut = if (skipImport) null else ByteArrayOutputStream()
            var entryBytes = 0L
            var tooLargeForText = false

            while (true) {
                val n = zis.read(buf)
                if (n <= 0) break
                totalUncompressed += n
                if (totalUncompressed > CodePathPolicy.MAX_ZIP_UNCOMPRESSED_BYTES) {
                    throw IllegalArgumentException(
                        "ZIP archive exceeds maximum uncompressed size of ${CodePathPolicy.MAX_ZIP_UNCOMPRESSED_BYTES} bytes.",
                    )
                }
                if (entryOut != null && !tooLargeForText) {
                    entryBytes += n
                    if (entryBytes > CodePathPolicy.MAX_TEXT_FILE_BYTES) {
                        tooLargeForText = true
                        entryOut.reset()
                    } else {
                        entryOut.write(buf, 0, n)
                    }
                }
            }
            zis.closeEntry()

            if (!skipImport && !tooLargeForText && entryOut != null) {
                val bytes = entryOut.toByteArray()
                if (!CodePathPolicy.isLikelyBinary(relPath, bytes)) {
                    writeEntry(relPath, String(bytes, Charsets.UTF_8))
                    imported++
                }
            }
        }
    }
    return imported
}
