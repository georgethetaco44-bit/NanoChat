package dev.nanochat.code.workspace

import org.json.JSONArray
import org.json.JSONObject

data class FileChangeSnapshot(
    val path: String,
    /** "CREATE", "EDIT", or "DELETE". */
    val operation: String,
    val beforeContent: String?,
    val afterContent: String?,
    val addedLines: Int,
    val removedLines: Int,
    val diff: String,
) {
    companion object {
        const val OP_CREATE = "CREATE"
        const val OP_EDIT = "EDIT"
        const val OP_DELETE = "DELETE"
    }
}

data class TurnChangeSnapshot(
    val id: String,
    val conversationId: Long,
    val workspaceId: Long?,
    val timestamp: Long,
    val summary: String,
    val changes: List<FileChangeSnapshot>,
    val reverted: Boolean = false,
)

/**
 * JSON encoder/decoder for `ActionCardKind.FILE_CHANGES` params so inline chat cards can
 * display compact diff counts and link to the Changes / Undo sheet.
 */
object FileChangesJson {
    fun encodeSummaryParams(snapshot: TurnChangeSnapshot): Map<String, String> {
        val totalAdded = snapshot.changes.sumOf { it.addedLines }
        val totalRemoved = snapshot.changes.sumOf { it.removedLines }
        val filesArr = JSONArray()
        for (c in snapshot.changes) {
            filesArr.put(
                JSONObject()
                    .put("path", c.path)
                    .put("op", c.operation)
                    .put("added", c.addedLines)
                    .put("removed", c.removedLines),
            )
        }
        return mapOf(
            "snapshot_id" to snapshot.id,
            "file_count" to snapshot.changes.size.toString(),
            "added" to totalAdded.toString(),
            "removed" to totalRemoved.toString(),
            "reverted" to snapshot.reverted.toString(),
            "files_json" to filesArr.toString(),
        )
    }

    data class SummaryItem(
        val path: String,
        val operation: String,
        val addedLines: Int,
        val removedLines: Int,
    )

    fun decodeSummaryItems(filesJson: String?): List<SummaryItem> {
        if (filesJson.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(filesJson)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val path = obj.optString("path", "").trim()
                    if (path.isNotEmpty()) {
                        add(
                            SummaryItem(
                                path = path,
                                operation = obj.optString("op", FileChangeSnapshot.OP_EDIT),
                                addedLines = obj.optInt("added", 0),
                                removedLines = obj.optInt("removed", 0),
                            ),
                        )
                    }
                }
            }
        }.getOrDefault(emptyList())
    }
}
