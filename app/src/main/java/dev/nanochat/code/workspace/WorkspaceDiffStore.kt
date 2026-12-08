package dev.nanochat.code.workspace

import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private enum class DiffKind {
    EQUAL,
    DELETE,
    INSERT,
}

private data class DiffOp(
    val kind: DiffKind,
    val line: String,
    val oldLineNo: Int,
    val newLineNo: Int,
)

private const val MAX_LCS_LINES = 2_500
private const val MAX_LCS_CELLS = 4_000_000L

/**
 * Computes a standard unified diff between [before] and [after] for workspace path [path].
 *
 * Uses pure-Kotlin LCS line diffing for normal files and gracefully falls back to a
 * prefix/suffix diff when line count exceeds [MAX_LCS_LINES] (or DP table exceeds cell cap).
 */
fun computeUnifiedDiff(
    path: String,
    before: String?,
    after: String?,
    contextLines: Int = 3,
): String {
    if (before == after) return ""

    val oldHeader = if (before == null) "--- /dev/null" else "--- a/$path"
    val newHeader = if (after == null) "+++ /dev/null" else "+++ b/$path"

    val ops = computeDiffOps(before, after)
    val changeIndices = ops.indices.filter { ops[it].kind != DiffKind.EQUAL }
    if (changeIndices.isEmpty()) {
        // Distinguish empty-file create/delete from identical content.
        return if (before == null || after == null) "$oldHeader\n$newHeader" else ""
    }

    val ctx = contextLines.coerceAtLeast(0)
    val hunkRanges = mutableListOf<IntRange>()
    var rangeStart = (changeIndices.first() - ctx).coerceAtLeast(0)
    var rangeEnd = (changeIndices.first() + ctx).coerceAtMost(ops.lastIndex)

    for (idx in 1 until changeIndices.size) {
        val changeIdx = changeIndices[idx]
        val nextStart = (changeIdx - ctx).coerceAtLeast(0)
        val nextEnd = (changeIdx + ctx).coerceAtMost(ops.lastIndex)
        if (nextStart <= rangeEnd + 1) {
            rangeEnd = maxOf(rangeEnd, nextEnd)
        } else {
            hunkRanges.add(rangeStart..rangeEnd)
            rangeStart = nextStart
            rangeEnd = nextEnd
        }
    }
    hunkRanges.add(rangeStart..rangeEnd)

    val sb = StringBuilder()
    sb.append(oldHeader).append('\n')
    sb.append(newHeader)

    for (range in hunkRanges) {
        val hunkOps = ops.subList(range.first, range.last + 1)
        val oldCount = hunkOps.count { it.kind != DiffKind.INSERT }
        val newCount = hunkOps.count { it.kind != DiffKind.DELETE }

        val firstOld = hunkOps.firstOrNull { it.kind != DiffKind.INSERT }
        val firstNew = hunkOps.firstOrNull { it.kind != DiffKind.DELETE }

        val oldStart = when {
            oldCount == 0 -> if (before == null) 0 else hunkOps.first().oldLineNo
            firstOld != null -> firstOld.oldLineNo
            else -> 0
        }
        val newStart = when {
            newCount == 0 -> if (after == null) 0 else hunkOps.first().newLineNo
            firstNew != null -> firstNew.newLineNo
            else -> 0
        }

        sb.append("\n@@ -").append(oldStart).append(',').append(oldCount)
            .append(" +").append(newStart).append(',').append(newCount).append(" @@")

        for (op in hunkOps) {
            sb.append('\n')
            when (op.kind) {
                DiffKind.EQUAL -> sb.append(' ').append(op.line)
                DiffKind.DELETE -> sb.append('-').append(op.line)
                DiffKind.INSERT -> sb.append('+').append(op.line)
            }
        }
    }

    return sb.toString()
}

/**
 * Counts `(addedLines, removedLines)` between [before] and [after].
 */
fun countDiffStats(before: String?, after: String?): Pair<Int, Int> {
    if (before == after) return 0 to 0
    val ops = computeDiffOps(before, after)
    var added = 0
    var removed = 0
    for (op in ops) {
        when (op.kind) {
            DiffKind.INSERT -> added++
            DiffKind.DELETE -> removed++
            DiffKind.EQUAL -> Unit
        }
    }
    return added to removed
}

private fun splitDiffLines(text: String?): List<String> {
    if (text.isNullOrEmpty()) return emptyList()
    val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
    val trimmedTrailing = if (normalized.endsWith('\n')) {
        normalized.substring(0, normalized.length - 1)
    } else {
        normalized
    }
    if (trimmedTrailing.isEmpty() && normalized == "\n") return listOf("")
    return trimmedTrailing.split('\n')
}

private fun computeDiffOps(before: String?, after: String?): List<DiffOp> {
    val oldLines = splitDiffLines(before)
    val newLines = splitDiffLines(after)
    if (oldLines.isEmpty() && newLines.isEmpty()) return emptyList()

    var prefixLen = 0
    val minSize = minOf(oldLines.size, newLines.size)
    while (prefixLen < minSize && oldLines[prefixLen] == newLines[prefixLen]) {
        prefixLen++
    }

    var suffixLen = 0
    while (
        suffixLen < (oldLines.size - prefixLen) &&
        suffixLen < (newLines.size - prefixLen) &&
        oldLines[oldLines.size - 1 - suffixLen] == newLines[newLines.size - 1 - suffixLen]
    ) {
        suffixLen++
    }

    val ops = ArrayList<DiffOp>(oldLines.size + newLines.size)
    var oldLine = 0
    var newLine = 0

    for (k in 0 until prefixLen) {
        oldLine++
        newLine++
        ops.add(DiffOp(DiffKind.EQUAL, oldLines[k], oldLine, newLine))
    }

    val oldMid = oldLines.subList(prefixLen, oldLines.size - suffixLen)
    val newMid = newLines.subList(prefixLen, newLines.size - suffixLen)

    if (oldMid.isNotEmpty() || newMid.isNotEmpty()) {
        val m = oldMid.size
        val n = newMid.size
        val useLcs = oldLines.size <= MAX_LCS_LINES &&
            newLines.size <= MAX_LCS_LINES &&
            m.toLong() * n.toLong() <= MAX_LCS_CELLS

        if (useLcs && m > 0 && n > 0) {
            val cols = n + 1
            val dp = IntArray((m + 1) * cols)
            for (i in m - 1 downTo 0) {
                val rowOffset = i * cols
                val nextRowOffset = (i + 1) * cols
                for (j in n - 1 downTo 0) {
                    dp[rowOffset + j] = if (oldMid[i] == newMid[j]) {
                        dp[nextRowOffset + j + 1] + 1
                    } else {
                        maxOf(dp[nextRowOffset + j], dp[rowOffset + j + 1])
                    }
                }
            }

            var i = 0
            var j = 0
            while (i < m && j < n) {
                if (oldMid[i] == newMid[j]) {
                    oldLine++
                    newLine++
                    ops.add(DiffOp(DiffKind.EQUAL, oldMid[i], oldLine, newLine))
                    i++
                    j++
                } else if (dp[(i + 1) * cols + j] >= dp[i * cols + j + 1]) {
                    oldLine++
                    ops.add(DiffOp(DiffKind.DELETE, oldMid[i], oldLine, newLine))
                    i++
                } else {
                    newLine++
                    ops.add(DiffOp(DiffKind.INSERT, newMid[j], oldLine, newLine))
                    j++
                }
            }
            while (i < m) {
                oldLine++
                ops.add(DiffOp(DiffKind.DELETE, oldMid[i], oldLine, newLine))
                i++
            }
            while (j < n) {
                newLine++
                ops.add(DiffOp(DiffKind.INSERT, newMid[j], oldLine, newLine))
                j++
            }
        } else {
            // Fast fallback when one side is empty or the file exceeds LCS limits.
            for (line in oldMid) {
                oldLine++
                ops.add(DiffOp(DiffKind.DELETE, line, oldLine, newLine))
            }
            for (line in newMid) {
                newLine++
                ops.add(DiffOp(DiffKind.INSERT, line, oldLine, newLine))
            }
        }
    }

    val oldSuffixStart = oldLines.size - suffixLen
    for (k in 0 until suffixLen) {
        oldLine++
        newLine++
        ops.add(DiffOp(DiffKind.EQUAL, oldLines[oldSuffixStart + k], oldLine, newLine))
    }

    return ops
}

/**
 * Persists per-conversation [TurnChangeSnapshot] histories atomically in
 * `File(baseDir, "conv_${conversationId}.json")`, capped at [MAX_SNAPSHOTS_PER_CONVERSATION]
 * most recent turns.
 */
class TurnSnapshotStore(
    private val baseDir: File,
) {
    private val mutex = Mutex()

    suspend fun save(snapshot: TurnChangeSnapshot) {
        if (snapshot.conversationId < 0L) return
        mutex.withLock {
            withContext(Dispatchers.IO) {
                val existing = readSnapshotsUnsafe(snapshot.conversationId)
                    .filterNot { it.id == snapshot.id }
                val updated = (listOf(snapshot) + existing)
                    .sortedByDescending { it.timestamp }
                    .take(MAX_SNAPSHOTS_PER_CONVERSATION)
                writeSnapshotsAtomicUnsafe(snapshot.conversationId, updated)
            }
        }
    }

    suspend fun loadAll(conversationId: Long): List<TurnChangeSnapshot> {
        if (conversationId < 0L) return emptyList()
        return mutex.withLock {
            withContext(Dispatchers.IO) {
                readSnapshotsUnsafe(conversationId)
            }
        }
    }

    suspend fun markReverted(conversationId: Long, snapshotId: String) {
        if (conversationId < 0L || snapshotId.isBlank()) return
        mutex.withLock {
            withContext(Dispatchers.IO) {
                val existing = readSnapshotsUnsafe(conversationId)
                if (existing.none { it.id == snapshotId && !it.reverted }) return@withContext
                val updated = existing.map { snap ->
                    if (snap.id == snapshotId) snap.copy(reverted = true) else snap
                }
                writeSnapshotsAtomicUnsafe(conversationId, updated)
            }
        }
    }

    suspend fun deleteForConversation(conversationId: Long) {
        if (conversationId < 0L) return
        mutex.withLock {
            withContext(Dispatchers.IO) {
                runCatching { fileFor(conversationId).delete() }
                runCatching { File(baseDir, "conv_${conversationId}.json.tmp").delete() }
            }
        }
    }

    suspend fun revertSnapshot(
        snapshot: TurnChangeSnapshot,
        backend: CodeWorkspaceBackend,
    ): Int {
        var count = 0
        for (change in snapshot.changes.asReversed()) {
            if (change.beforeContent != null) {
                backend.writeFile(change.path, change.beforeContent)
                count++
            } else {
                if (backend.deleteFile(change.path)) {
                    count++
                }
            }
        }
        markReverted(snapshot.conversationId, snapshot.id)
        return count
    }

    private fun fileFor(conversationId: Long): File = File(baseDir, "conv_${conversationId}.json")

    private fun readSnapshotsUnsafe(conversationId: Long): List<TurnChangeSnapshot> {
        val file = fileFor(conversationId)
        if (!file.exists() || !file.isFile) return emptyList()
        return runCatching {
            decodeList(file.readText(Charsets.UTF_8))
        }.getOrDefault(emptyList())
    }

    private fun writeSnapshotsAtomicUnsafe(
        conversationId: Long,
        snapshots: List<TurnChangeSnapshot>,
    ) {
        baseDir.mkdirs()
        val target = fileFor(conversationId)
        val tmp = File(baseDir, "${target.name}.tmp")
        tmp.writeText(encodeList(snapshots), Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    companion object {
        const val MAX_SNAPSHOTS_PER_CONVERSATION = 20

        internal fun encodeList(snapshots: List<TurnChangeSnapshot>): String {
            val root = JSONArray()
            for (snap in snapshots) {
                val changesArr = JSONArray()
                for (c in snap.changes) {
                    val cObj = JSONObject()
                        .put("path", c.path)
                        .put("operation", c.operation)
                        .put("beforeContent", c.beforeContent ?: JSONObject.NULL)
                        .put("afterContent", c.afterContent ?: JSONObject.NULL)
                        .put("addedLines", c.addedLines)
                        .put("removedLines", c.removedLines)
                        .put("diff", c.diff)
                    changesArr.put(cObj)
                }
                val sObj = JSONObject()
                    .put("id", snap.id)
                    .put("conversationId", snap.conversationId)
                    .put("workspaceId", snap.workspaceId ?: JSONObject.NULL)
                    .put("timestamp", snap.timestamp)
                    .put("summary", snap.summary)
                    .put("changes", changesArr)
                    .put("reverted", snap.reverted)
                root.put(sObj)
            }
            return root.toString()
        }

        internal fun decodeList(json: String): List<TurnChangeSnapshot> {
            val arr = JSONArray(json)
            val result = ArrayList<TurnChangeSnapshot>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id", "").trim()
                if (id.isEmpty()) continue
                val changesArr = obj.optJSONArray("changes") ?: JSONArray()
                val changes = ArrayList<FileChangeSnapshot>(changesArr.length())
                for (j in 0 until changesArr.length()) {
                    val cObj = changesArr.optJSONObject(j) ?: continue
                    val path = cObj.optString("path", "").trim()
                    if (path.isEmpty()) continue
                    changes.add(
                        FileChangeSnapshot(
                            path = path,
                            operation = cObj.optString("operation", FileChangeSnapshot.OP_EDIT),
                            beforeContent = if (cObj.isNull("beforeContent")) null else cObj.getString("beforeContent"),
                            afterContent = if (cObj.isNull("afterContent")) null else cObj.getString("afterContent"),
                            addedLines = cObj.optInt("addedLines", 0),
                            removedLines = cObj.optInt("removedLines", 0),
                            diff = cObj.optString("diff", ""),
                        ),
                    )
                }
                result.add(
                    TurnChangeSnapshot(
                        id = id,
                        conversationId = obj.optLong("conversationId", 0L),
                        workspaceId = if (obj.isNull("workspaceId")) null else obj.getLong("workspaceId"),
                        timestamp = obj.optLong("timestamp", 0L),
                        summary = obj.optString("summary", ""),
                        changes = changes,
                        reverted = obj.optBoolean("reverted", false),
                    ),
                )
            }
            return result
        }
    }
}
