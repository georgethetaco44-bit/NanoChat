package dev.nanochat.code.workspace

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Thread-safe in-memory [CodeWorkspaceBackend] for ephemeral sessions and JVM unit tests.
 */
class InMemoryWorkspaceBackend(
    override val workspaceId: Long = 0L,
    override val displayName: String = "Memory Workspace",
    initialFiles: Map<String, String> = emptyMap(),
) : CodeWorkspaceBackend {
    override val isExternalSaf: Boolean = false

    private data class StoredFile(
        val content: String,
        val sizeBytes: Long,
        val lastModified: Long,
    )

    private val lock = Any()
    private val files = LinkedHashMap<String, StoredFile>()

    init {
        val now = System.currentTimeMillis()
        for ((rawPath, content) in initialFiles) {
            val rel = CodePathPolicy.normalizeRelativePath(rawPath, allowHidden = true) ?: continue
            if (CodePathPolicy.isLikelyBinary(rel)) continue
            val bytes = content.toByteArray(Charsets.UTF_8)
            files[rel] = StoredFile(
                content = content,
                sizeBytes = bytes.size.toLong(),
                lastModified = now,
            )
        }
    }

    override suspend fun listFiles(
        prefix: String,
        includeIgnored: Boolean,
        maxEntries: Int,
    ): List<WorkspaceFileEntry> {
        if (maxEntries <= 0) return emptyList()
        val cleanPrefix = CodePathPolicy.normalizePrefix(prefix) ?: return emptyList()
        if (!includeIgnored && cleanPrefix.isNotEmpty() && CodePathPolicy.hasIgnoredSegment(cleanPrefix)) {
            return emptyList()
        }
        val slashPrefix = if (cleanPrefix.isEmpty()) "" else "$cleanPrefix/"
        val snapshot = synchronized(lock) { files.entries.map { it.key to it.value } }

        return snapshot
            .asSequence()
            .filter { (path, _) ->
                (slashPrefix.isEmpty() || path.startsWith(slashPrefix)) &&
                    (includeIgnored || !CodePathPolicy.hasIgnoredSegment(path))
            }
            .sortedBy { it.first }
            .take(maxEntries)
            .map { (path, stored) ->
                WorkspaceFileEntry(
                    path = path,
                    isDirectory = false,
                    sizeBytes = stored.sizeBytes,
                    lastModified = stored.lastModified,
                )
            }
            .toList()
    }

    override suspend fun readFile(path: String): String? {
        val rel = CodePathPolicy.normalizeRelativePath(path, allowHidden = true) ?: return null
        if (CodePathPolicy.isLikelyBinary(rel)) return null
        val stored = synchronized(lock) { files[rel] } ?: return null
        val bytes = stored.content.toByteArray(Charsets.UTF_8)
        val bounded = if (bytes.size > CodePathPolicy.MAX_TEXT_FILE_BYTES) {
            bytes.copyOf(CodePathPolicy.MAX_TEXT_FILE_BYTES)
        } else {
            bytes
        }
        if (CodePathPolicy.isLikelyBinary(rel, bounded)) return null
        return String(bounded, Charsets.UTF_8)
    }

    override suspend fun writeFile(path: String, content: String) {
        val rel = CodePathPolicy.normalizeRelativePath(path, allowHidden = false)
            ?: throw IllegalArgumentException("Invalid workspace path: $path")
        require(!CodePathPolicy.isLikelyBinary(rel)) {
            "Cannot write binary file as text: $rel"
        }
        val sizeBytes = content.toByteArray(Charsets.UTF_8).size.toLong()
        val now = System.currentTimeMillis()
        synchronized(lock) {
            files[rel] = StoredFile(
                content = content,
                sizeBytes = sizeBytes,
                lastModified = now,
            )
        }
    }

    override suspend fun deleteFile(path: String): Boolean {
        val rel = CodePathPolicy.normalizeRelativePath(path, allowHidden = false) ?: return false
        return synchronized(lock) {
            files.remove(rel) != null
        }
    }

    override suspend fun exists(path: String): Boolean {
        val rel = CodePathPolicy.normalizeRelativePath(path, allowHidden = true) ?: return false
        return synchronized(lock) { rel in files }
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

    override suspend fun exportZip(): ByteArray {
        val entries = listFiles(includeIgnored = false, maxEntries = MAX_ZIP_ENTRIES)
        val baos = ByteArrayOutputStream()
        var totalBytes = 0L
        ZipOutputStream(baos).use { zos ->
            for (entry in entries) {
                val content = synchronized(lock) { files[entry.path]?.content } ?: continue
                val bytes = content.toByteArray(Charsets.UTF_8)
                totalBytes += bytes.size
                if (totalBytes > CodePathPolicy.MAX_ZIP_UNCOMPRESSED_BYTES) {
                    throw IllegalStateException(
                        "Workspace exceeds maximum ZIP export size of ${CodePathPolicy.MAX_ZIP_UNCOMPRESSED_BYTES} bytes.",
                    )
                }
                zos.putNextEntry(ZipEntry(entry.path))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    override suspend fun importZip(zipBytes: ByteArray): Int =
        importZipEntries(zipBytes) { relPath, content ->
            writeFile(relPath, content)
        }
}
