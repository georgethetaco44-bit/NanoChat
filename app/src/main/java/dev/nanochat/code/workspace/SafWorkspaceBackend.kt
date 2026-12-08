package dev.nanochat.code.workspace

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * External device folder workspace backed by Android Storage Access Framework (SAF) tree URIs
 * using [DocumentsContract] directly.
 */
class SafWorkspaceBackend(
    private val context: Context,
    override val workspaceId: Long,
    override val displayName: String,
    private val treeUri: Uri,
) : CodeWorkspaceBackend {
    override val isExternalSaf: Boolean = true

    private val rootDocId: String = requireNotNull(DocumentsContract.getTreeDocumentId(treeUri)) {
        "Invalid SAF tree URI: $treeUri"
    }

    private val cacheLock = Any()
    private val fileDocIdCache = HashMap<String, String>()
    private val dirDocIdCache = HashMap<String, String>().apply {
        put("", rootDocId)
    }

    private data class SafChild(
        val docId: String,
        val name: String,
        val isDirectory: Boolean,
        val sizeBytes: Long,
        val lastModified: Long,
    )

    override suspend fun listFiles(
        prefix: String,
        includeIgnored: Boolean,
        maxEntries: Int,
    ): List<WorkspaceFileEntry> = withContext(Dispatchers.IO) {
        if (maxEntries <= 0) return@withContext emptyList()
        val cleanPrefix = CodePathPolicy.normalizePrefix(prefix) ?: return@withContext emptyList()
        if (!includeIgnored && cleanPrefix.isNotEmpty() && CodePathPolicy.hasIgnoredSegment(cleanPrefix)) {
            return@withContext emptyList()
        }

        withSafAccess {
            invalidateCacheForPrefix(cleanPrefix)
            val startDocId = if (cleanPrefix.isEmpty()) {
                rootDocId
            } else {
                resolveDirDocId(cleanPrefix) ?: return@withSafAccess emptyList()
            }

            val entries = mutableListOf<WorkspaceFileEntry>()
            val queue = ArrayDeque<Pair<String, String>>()
            queue.addLast(cleanPrefix to startDocId)

            while (queue.isNotEmpty() && entries.size < maxEntries) {
                val (relDir, dirDocId) = queue.removeFirst()
                val children = queryChildren(dirDocId).sortedBy { it.name }
                for (child in children) {
                    if (!isSafeSingleSegment(child.name)) continue
                    val childRel = if (relDir.isEmpty()) child.name else "$relDir/${child.name}"
                    if (!includeIgnored && CodePathPolicy.hasIgnoredSegment(childRel)) continue

                    if (child.isDirectory) {
                        synchronized(cacheLock) {
                            dirDocIdCache[childRel] = child.docId
                        }
                        queue.addLast(childRel to child.docId)
                    } else {
                        synchronized(cacheLock) {
                            fileDocIdCache[childRel] = child.docId
                        }
                        entries.add(
                            WorkspaceFileEntry(
                                path = childRel,
                                isDirectory = false,
                                sizeBytes = child.sizeBytes.coerceAtLeast(0L),
                                lastModified = child.lastModified.coerceAtLeast(0L),
                            ),
                        )
                        if (entries.size >= maxEntries) break
                    }
                }
            }

            entries.sortBy { it.path }
            entries
        }
    }

    override suspend fun readFile(path: String): String? = withContext(Dispatchers.IO) {
        val rel = CodePathPolicy.normalizeRelativePath(path, allowHidden = true) ?: return@withContext null
        if (CodePathPolicy.isLikelyBinary(rel)) return@withContext null

        withSafAccess {
            val bytes = readBoundedFileBytes(rel, CodePathPolicy.MAX_TEXT_FILE_BYTES) ?: return@withSafAccess null
            if (CodePathPolicy.isLikelyBinary(rel, bytes)) return@withSafAccess null
            String(bytes, Charsets.UTF_8)
        }
    }

    override suspend fun writeFile(path: String, content: String): Unit = withContext(Dispatchers.IO) {
        val rel = CodePathPolicy.normalizeRelativePath(path, allowHidden = false)
            ?: throw IllegalArgumentException("Invalid workspace path: $path")
        require(!CodePathPolicy.isLikelyBinary(rel)) {
            "Cannot write binary file as text: $rel"
        }

        withSafAccess {
            val resolver = context.contentResolver
            val segments = rel.split('/')
            val fileName = segments.last()
            val parentSegments = segments.dropLast(1)

            var currentDirDocId = rootDocId
            val currentPathBuilder = StringBuilder()
            for (seg in parentSegments) {
                if (currentPathBuilder.isNotEmpty()) currentPathBuilder.append('/')
                currentPathBuilder.append(seg)
                val curPath = currentPathBuilder.toString()

                val cachedDirId = synchronized(cacheLock) { dirDocIdCache[curPath] }
                currentDirDocId = if (cachedDirId != null) {
                    cachedDirId
                } else {
                    val existing = queryChildren(currentDirDocId).firstOrNull { it.name == seg }
                    val dirId = when {
                        existing != null && existing.isDirectory -> existing.docId
                        existing != null -> throw IllegalArgumentException(
                            "Cannot create directory '$curPath': a file with that name already exists.",
                        )
                        else -> {
                            val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, currentDirDocId)
                            val createdUri = DocumentsContract.createDocument(
                                resolver,
                                parentUri,
                                DocumentsContract.Document.MIME_TYPE_DIR,
                                seg,
                            ) ?: throw IllegalStateException("Failed to create directory '$curPath'.")
                            DocumentsContract.getDocumentId(createdUri)
                        }
                    }
                    synchronized(cacheLock) {
                        dirDocIdCache[curPath] = dirId
                    }
                    dirId
                }
            }

            val existingChild = queryChildren(currentDirDocId).firstOrNull { it.name == fileName }
            val fileDocId = when {
                existingChild != null && existingChild.isDirectory -> {
                    throw IllegalArgumentException("Cannot overwrite directory with file: $rel")
                }
                existingChild != null -> existingChild.docId
                else -> {
                    val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, currentDirDocId)
                    val createdUri = DocumentsContract.createDocument(
                        resolver,
                        parentUri,
                        inferMimeType(fileName),
                        fileName,
                    ) ?: throw IllegalStateException("Failed to create file '$rel'.")
                    DocumentsContract.getDocumentId(createdUri)
                }
            }

            val fileUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, fileDocId)
            val outputStream = try {
                resolver.openOutputStream(fileUri, "wt")
            } catch (e: SecurityException) {
                throw e
            } catch (_: Exception) {
                resolver.openOutputStream(fileUri, "w")
            } ?: throw IllegalStateException("Unable to open output stream for '$rel'.")

            outputStream.use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
                out.flush()
            }

            synchronized(cacheLock) {
                fileDocIdCache[rel] = fileDocId
            }
        }
    }

    override suspend fun deleteFile(path: String): Boolean = withContext(Dispatchers.IO) {
        val rel = CodePathPolicy.normalizeRelativePath(path, allowHidden = false) ?: return@withContext false

        withSafAccess {
            val docId = resolveFileDocId(rel) ?: return@withSafAccess false
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            val deleted = try {
                DocumentsContract.deleteDocument(context.contentResolver, docUri)
            } catch (e: SecurityException) {
                throw e
            } catch (_: Exception) {
                false
            }
            synchronized(cacheLock) {
                fileDocIdCache.remove(rel)
            }
            deleted
        }
    }

    override suspend fun exists(path: String): Boolean = withContext(Dispatchers.IO) {
        val rel = CodePathPolicy.normalizeRelativePath(path, allowHidden = true) ?: return@withContext false
        withSafAccess {
            resolveFileDocId(rel) != null
        }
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
        withSafAccess {
            val resolver = context.contentResolver
            val baos = ByteArrayOutputStream()
            var totalBytes = 0L
            ZipOutputStream(baos).use { zos ->
                val buf = ByteArray(8192)
                for (entry in entries) {
                    val docId = resolveFileDocId(entry.path) ?: continue
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    val input = try {
                        resolver.openInputStream(docUri)
                    } catch (e: SecurityException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    } ?: continue
                    zos.putNextEntry(ZipEntry(entry.path))
                    input.use { stream ->
                        while (true) {
                            val n = stream.read(buf)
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
    }

    override suspend fun importZip(zipBytes: ByteArray): Int = withContext(Dispatchers.IO) {
        importZipEntries(zipBytes) { relPath, content ->
            writeFile(relPath, content)
        }
    }

    private fun readBoundedFileBytes(rel: String, maxBytes: Int): ByteArray? {
        val resolver = context.contentResolver
        val initialDocId = resolveFileDocId(rel) ?: return null
        val firstAttempt = openAndRead(resolver, initialDocId, maxBytes)
        if (firstAttempt != null) return firstAttempt

        // Cached docId may be stale if file was recreated externally; evict and retry once.
        synchronized(cacheLock) {
            fileDocIdCache.remove(rel)
        }
        val freshDocId = resolveFileDocId(rel) ?: return null
        if (freshDocId == initialDocId) return null
        return openAndRead(resolver, freshDocId, maxBytes)
    }

    private fun openAndRead(
        resolver: ContentResolver,
        docId: String,
        maxBytes: Int,
    ): ByteArray? {
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        val stream = try {
            resolver.openInputStream(docUri)
        } catch (e: SecurityException) {
            throw e
        } catch (_: FileNotFoundException) {
            return null
        } catch (_: Exception) {
            return null
        } ?: return null
        return stream.use { readBoundedBytes(it, maxBytes) }
    }

    private fun resolveFileDocId(relPath: String): String? {
        synchronized(cacheLock) {
            fileDocIdCache[relPath]?.let { return it }
        }
        val segments = relPath.split('/')
        val parentRel = segments.dropLast(1).joinToString("/")
        val fileName = segments.last()
        val parentDocId = if (parentRel.isEmpty()) rootDocId else resolveDirDocId(parentRel) ?: return null
        val children = queryChildren(parentDocId)
        var foundFileId: String? = null
        synchronized(cacheLock) {
            for (child in children) {
                if (!isSafeSingleSegment(child.name)) continue
                val childPath = if (parentRel.isEmpty()) child.name else "$parentRel/${child.name}"
                if (child.isDirectory) {
                    dirDocIdCache[childPath] = child.docId
                } else {
                    fileDocIdCache[childPath] = child.docId
                    if (child.name == fileName) {
                        foundFileId = child.docId
                    }
                }
            }
        }
        return foundFileId
    }

    private fun resolveDirDocId(relDir: String): String? {
        if (relDir.isEmpty()) return rootDocId
        synchronized(cacheLock) {
            dirDocIdCache[relDir]?.let { return it }
        }
        val segments = relDir.split('/')
        var currentDocId = rootDocId
        val pathBuilder = StringBuilder()
        for (seg in segments) {
            if (pathBuilder.isNotEmpty()) pathBuilder.append('/')
            pathBuilder.append(seg)
            val curPath = pathBuilder.toString()
            val cached = synchronized(cacheLock) { dirDocIdCache[curPath] }
            if (cached != null) {
                currentDocId = cached
                continue
            }
            val children = queryChildren(currentDocId)
            var matchedDirId: String? = null
            synchronized(cacheLock) {
                val parentPrefix = curPath.substringBeforeLast('/', "")
                for (child in children) {
                    if (!isSafeSingleSegment(child.name)) continue
                    val childPath = if (parentPrefix.isEmpty()) child.name else "$parentPrefix/${child.name}"
                    if (child.isDirectory) {
                        dirDocIdCache[childPath] = child.docId
                        if (child.name == seg) matchedDirId = child.docId
                    } else {
                        fileDocIdCache[childPath] = child.docId
                    }
                }
            }
            currentDocId = matchedDirId ?: return null
        }
        return currentDocId
    }

    private fun queryChildren(parentDocId: String): List<SafChild> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val cursor = context.contentResolver.query(childrenUri, PROJECTION, null, null, null)
            ?: return emptyList()
        return cursor.use { c ->
            val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            val modIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            if (idIdx < 0 || nameIdx < 0) return@use emptyList()

            val result = mutableListOf<SafChild>()
            while (c.moveToNext()) {
                val docId = if (c.isNull(idIdx)) null else c.getString(idIdx)
                val name = if (c.isNull(nameIdx)) null else c.getString(nameIdx)
                if (docId.isNullOrEmpty() || name.isNullOrEmpty()) continue
                val mime = if (mimeIdx >= 0 && !c.isNull(mimeIdx)) c.getString(mimeIdx) else ""
                val size = if (sizeIdx >= 0 && !c.isNull(sizeIdx)) c.getLong(sizeIdx) else 0L
                val lastMod = if (modIdx >= 0 && !c.isNull(modIdx)) c.getLong(modIdx) else 0L
                result.add(
                    SafChild(
                        docId = docId,
                        name = name,
                        isDirectory = mime == DocumentsContract.Document.MIME_TYPE_DIR,
                        sizeBytes = size,
                        lastModified = lastMod,
                    ),
                )
            }
            result
        }
    }

    private fun invalidateCacheForPrefix(cleanPrefix: String) {
        synchronized(cacheLock) {
            if (cleanPrefix.isEmpty()) {
                fileDocIdCache.clear()
                dirDocIdCache.clear()
                dirDocIdCache[""] = rootDocId
            } else {
                val slashPrefix = "$cleanPrefix/"
                fileDocIdCache.keys.removeAll { it == cleanPrefix || it.startsWith(slashPrefix) }
                dirDocIdCache.keys.removeAll { it.startsWith(slashPrefix) }
            }
        }
    }

    private fun isSafeSingleSegment(name: String): Boolean =
        name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\\' !in name

    private inline fun <T> withSafAccess(block: () -> T): T =
        try {
            block()
        } catch (e: SecurityException) {
            throw IllegalStateException(
                "Permission to access this folder was revoked. Re-link the folder.",
                e,
            )
        }

    companion object {
        private val PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )

        private fun inferMimeType(fileName: String): String {
            val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
            return when (ext) {
                "html", "htm" -> "text/html"
                "css" -> "text/css"
                "js", "mjs", "cjs" -> "application/javascript"
                "json" -> "application/json"
                "xml" -> "application/xml"
                "md", "markdown" -> "text/markdown"
                "csv" -> "text/csv"
                "svg" -> "image/svg+xml"
                else -> "text/plain"
            }
        }
    }
}
