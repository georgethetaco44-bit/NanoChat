package dev.nanochat.data

import android.content.Context
import dev.nanochat.ai.ActionCard
import dev.nanochat.ai.ActionCardKind
import dev.nanochat.ai.PromptFormat
import dev.nanochat.ai.miniapp.MiniAppHtml
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** Persistent metadata and HTML payload for a user-saved offline mini-app. */
data class SavedMiniApp(
    val id: String,
    val title: String,
    val html: String,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val sourceConversationId: Long? = null,
)

/**
 * Thread-safe JSON store for user-saved offline mini-apps, ordered by [SavedMiniApp.updatedAt] descending.
 */
class SavedMiniAppStore(
    private val file: File,
) {
    constructor(context: Context) : this(File(context.filesDir, FILE_NAME))

    private val lock = Any()
    private val _apps = MutableStateFlow(loadFromDisk())
    val apps: StateFlow<List<SavedMiniApp>> = _apps.asStateFlow()

    /**
     * Saves a mini-app, deduplicating by non-blank [existingId] or exact matching normalized [html].
     * Preserves [SavedMiniApp.createdAt] on update and persists atomically.
     */
    fun save(
        title: String,
        html: String,
        sourceConversationId: Long? = null,
        existingId: String? = null,
    ): SavedMiniApp {
        val cleanTitle = sanitizeTitle(title)
        val normalizedHtml = normalizeHtml(html)
        val targetId = existingId?.trim()?.takeIf { it.isNotEmpty() }

        synchronized(lock) {
            val current = _apps.value
            val existing = (targetId?.let { id -> current.firstOrNull { it.id == id } })
                ?: current.firstOrNull { normalizeHtml(it.html) == normalizedHtml }
            val now = System.currentTimeMillis()
            val entry = if (existing != null) {
                SavedMiniApp(
                    id = existing.id,
                    title = cleanTitle,
                    html = normalizedHtml,
                    createdAt = existing.createdAt,
                    updatedAt = now,
                    sourceConversationId = sourceConversationId ?: existing.sourceConversationId,
                )
            } else {
                SavedMiniApp(
                    id = UUID.randomUUID().toString(),
                    title = cleanTitle,
                    html = normalizedHtml,
                    createdAt = now,
                    updatedAt = now,
                    sourceConversationId = sourceConversationId,
                )
            }
            val updated = (listOf(entry) + current.filterNot { it.id == entry.id })
                .sortedByDescending { it.updatedAt }
            writeAtomically(updated)
            _apps.value = updated
            return entry
        }
    }

    /** Renames an existing saved mini-app to [newTitle] (ignored if blank or missing). */
    fun rename(id: String, newTitle: String) {
        val cleanTitle = newTitle.trim().take(MAX_TITLE_CHARS).trimEnd()
        if (cleanTitle.isEmpty()) return
        synchronized(lock) {
            val current = _apps.value
            val target = current.firstOrNull { it.id == id } ?: return
            val updatedItem = target.copy(
                title = cleanTitle,
                updatedAt = System.currentTimeMillis(),
            )
            val updatedList = (listOf(updatedItem) + current.filterNot { it.id == id })
                .sortedByDescending { it.updatedAt }
            writeAtomically(updatedList)
            _apps.value = updatedList
        }
    }

    /** Deletes the saved mini-app with [id], if present. */
    fun delete(id: String) {
        synchronized(lock) {
            val current = _apps.value
            val updatedList = current.filterNot { it.id == id }
            if (updatedList.size == current.size) return
            writeAtomically(updatedList)
            _apps.value = updatedList
        }
    }

    /** Finds a saved mini-app whose normalized HTML matches [html], or null if none. */
    fun findByHtml(html: String): SavedMiniApp? {
        val target = normalizeHtml(html)
        return synchronized(lock) {
            _apps.value.firstOrNull { normalizeHtml(it.html) == target }
        }
    }

    /** Converts a saved mini-app into an offline [ActionCard] ready for inline or fullscreen rendering. */
    fun toActionCard(app: SavedMiniApp): ActionCard = ActionCard(
        kind = ActionCardKind.MINI_APP,
        title = app.title,
        subtitle = "Saved mini-app · offline",
        params = mapOf(
            "html" to app.html,
            "title" to app.title,
            "saved_id" to app.id,
        ),
    )

    private fun loadFromDisk(): List<SavedMiniApp> {
        if (!file.exists() || !file.isFile) return emptyList()
        return runCatching {
            decode(file.readText(Charsets.UTF_8))
        }.getOrDefault(emptyList())
    }

    private fun writeAtomically(items: List<SavedMiniApp>) {
        val parent = file.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmp = if (parent != null) {
            File(parent, "${file.name}.tmp")
        } else {
            File("${file.name}.tmp")
        }
        tmp.writeText(encode(items), Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }

    private fun sanitizeTitle(raw: String): String =
        raw.trim().take(MAX_TITLE_CHARS).trimEnd().ifEmpty { DEFAULT_TITLE }

    private fun normalizeHtml(raw: String): String =
        PromptFormat.clamp(raw.trim(), MiniAppHtml.MAX_HTML_CHARS).first

    private fun encode(items: List<SavedMiniApp>): String {
        val array = JSONArray()
        for (item in items) {
            val obj = JSONObject()
                .put("id", item.id)
                .put("title", item.title)
                .put("html", item.html)
                .put("createdAt", item.createdAt)
                .put("updatedAt", item.updatedAt)
            item.sourceConversationId?.let { obj.put("sourceConversationId", it) }
            array.put(obj)
        }
        return array.toString()
    }

    private fun decode(json: String): List<SavedMiniApp> {
        if (json.isBlank()) return emptyList()
        val array = JSONArray(json)
        val seenIds = HashSet<String>(array.length())
        val out = ArrayList<SavedMiniApp>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val id = obj.optStringOrNull("id")?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            if (!seenIds.add(id)) continue
            val rawHtml = obj.optStringOrNull("html") ?: continue
            val html = normalizeHtml(rawHtml)
            val title = sanitizeTitle(obj.optStringOrNull("title").orEmpty())
            val now = System.currentTimeMillis()
            val createdAt = obj.optLongOrNull("createdAt") ?: now
            val updatedAt = obj.optLongOrNull("updatedAt") ?: createdAt
            val sourceConversationId = obj.optLongOrNull("sourceConversationId")
            out += SavedMiniApp(
                id = id,
                title = title,
                html = html,
                createdAt = createdAt,
                updatedAt = updatedAt,
                sourceConversationId = sourceConversationId,
            )
        }
        return out.sortedByDescending { it.updatedAt }
    }

    private fun JSONObject.optStringOrNull(key: String): String? {
        if (!has(key) || isNull(key)) return null
        val raw = opt(key) ?: return null
        if (raw == JSONObject.NULL) return null
        return raw as? String ?: raw.toString()
    }

    private fun JSONObject.optLongOrNull(key: String): Long? {
        if (!has(key) || isNull(key)) return null
        return when (val raw = opt(key)) {
            is Number -> {
                val d = raw.toDouble()
                if (d.isFinite()) raw.toLong() else null
            }
            is String -> raw.toLongOrNull()
            else -> null
        }
    }

    companion object {
        const val FILE_NAME = "saved_mini_apps.json"
        private const val MAX_TITLE_CHARS = 60
        private const val DEFAULT_TITLE = "Mini App"
    }
}
