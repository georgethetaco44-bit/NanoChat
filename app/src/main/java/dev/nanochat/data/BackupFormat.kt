package dev.nanochat.data

import dev.nanochat.ai.NanoMode
import dev.nanochat.settings.PresetsJson
import dev.nanochat.settings.PromptPreset
import dev.nanochat.settings.Settings
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

class BackupFormatException(message: String, cause: Throwable? = null) : Exception(message, cause)

data class BackupSettingsSnapshot(
    val defaultMode: String = NanoMode.FULL.name,
    val defaultThinking: Boolean = false,
    val systemPrompt: String = "",
    val preferPreview: Boolean = true,
    val temperature: Float? = null,
    val defaultWebSearch: Boolean = false,
    val localToolsEnabled: Boolean = true,
    val urlFetchEnabled: Boolean = true,
    val offlineWikiEnabled: Boolean = true,
    val deviceActionsEnabled: Boolean = false,
    val codeExecutionEnabled: Boolean = true,
    val autoTitleEnabled: Boolean = true,
    val autoCompactEnabled: Boolean = false,
    val speechLocaleTag: String = "",
    val ttsRate: Float = 1.0f,
    val ttsVoiceName: String = "",
    val ttsAutoSpeak: Boolean = false,
    val biometricLockEnabled: Boolean = false,
    val sessionCacheEnabled: Boolean = true,
    val agentMaxCalls: Int = 14,
    val agentSandboxTimeoutSec: Int = 8,
    val miniAppAutoRunInline: Boolean = true,
) {
    fun toSettings(existingBraveApiKey: String = ""): Settings = Settings(
        defaultMode = NanoMode.parse(defaultMode),
        defaultThinking = defaultThinking,
        systemPrompt = systemPrompt,
        preferPreview = preferPreview,
        temperature = sanitizeBackupTemperature(temperature),
        braveApiKey = existingBraveApiKey,
        defaultWebSearch = defaultWebSearch,
        localToolsEnabled = localToolsEnabled,
        urlFetchEnabled = urlFetchEnabled,
        offlineWikiEnabled = offlineWikiEnabled,
        deviceActionsEnabled = deviceActionsEnabled,
        codeExecutionEnabled = codeExecutionEnabled,
        autoTitleEnabled = autoTitleEnabled,
        autoCompactEnabled = autoCompactEnabled,
        speechLocaleTag = speechLocaleTag,
        ttsRate = sanitizeBackupTtsRate(ttsRate),
        ttsVoiceName = ttsVoiceName,
        ttsAutoSpeak = ttsAutoSpeak,
        biometricLockEnabled = biometricLockEnabled,
        sessionCacheEnabled = sessionCacheEnabled,
        agentMaxCalls = sanitizeBackupAgentMaxCalls(agentMaxCalls),
        agentSandboxTimeoutSec = sanitizeBackupAgentSandboxTimeoutSec(agentSandboxTimeoutSec),
        miniAppAutoRunInline = miniAppAutoRunInline,
    )

    companion object {
        fun fromSettings(s: Settings): BackupSettingsSnapshot = BackupSettingsSnapshot(
            defaultMode = s.defaultMode.name,
            defaultThinking = s.defaultThinking,
            systemPrompt = s.systemPrompt,
            preferPreview = s.preferPreview,
            temperature = sanitizeBackupTemperature(s.temperature),
            defaultWebSearch = s.defaultWebSearch,
            localToolsEnabled = s.localToolsEnabled,
            urlFetchEnabled = s.urlFetchEnabled,
            offlineWikiEnabled = s.offlineWikiEnabled,
            deviceActionsEnabled = s.deviceActionsEnabled,
            codeExecutionEnabled = s.codeExecutionEnabled,
            autoTitleEnabled = s.autoTitleEnabled,
            autoCompactEnabled = s.autoCompactEnabled,
            speechLocaleTag = s.speechLocaleTag,
            ttsRate = sanitizeBackupTtsRate(s.ttsRate),
            ttsVoiceName = s.ttsVoiceName,
            ttsAutoSpeak = s.ttsAutoSpeak,
            biometricLockEnabled = s.biometricLockEnabled,
            sessionCacheEnabled = s.sessionCacheEnabled,
            agentMaxCalls = sanitizeBackupAgentMaxCalls(s.agentMaxCalls),
            agentSandboxTimeoutSec = sanitizeBackupAgentSandboxTimeoutSec(s.agentSandboxTimeoutSec),
            miniAppAutoRunInline = s.miniAppAutoRunInline,
        )
    }
}

data class BackupPayload(
    val schemaVersion: Int,
    val exportedAt: Long,
    val projects: List<ProjectEntity>,
    val projectSources: List<ProjectSourceEntity>,
    val conversations: List<ConversationEntity>,
    val messages: List<MessageEntity>,
    val attachments: List<AttachmentEntity>,
    val customPresets: List<PromptPreset>,
    val settings: BackupSettingsSnapshot?,
    val images: Map<String, ByteArray>,
)

data class BackupSummary(
    val projects: Int,
    val sources: Int,
    val conversations: Int,
    val messages: Int,
    val customPresets: Int,
    val images: Int,
    val exportedAt: Long,
)

private fun sanitizeBackupTemperature(value: Float?): Float? =
    value?.takeIf { it.isFinite() }?.coerceIn(0f, 2f)

private fun sanitizeBackupTtsRate(value: Float): Float =
    value.takeIf { it.isFinite() }?.coerceIn(0.5f, 2.0f) ?: 1.0f

private fun sanitizeBackupAgentMaxCalls(value: Int): Int =
    value.coerceIn(6, 24)

private fun sanitizeBackupAgentSandboxTimeoutSec(value: Int): Int =
    value.coerceIn(3, 20)

/**
 * Pure-JVM ZIP + JSON serializer for NanoChat full backups (`backup.json` + `attachments/<file>`).
 * Enforces strict Zip Slip path checks and bounded decompression limits.
 */
object BackupFormat {
    const val SCHEMA_VERSION = 1
    const val BACKUP_JSON_ENTRY = "backup.json"
    const val ATTACHMENTS_PREFIX = "attachments/"
    const val MAX_BACKUP_JSON_BYTES = 32 * 1024 * 1024
    const val MAX_TOTAL_UNCOMPRESSED_BYTES = 100 * 1024 * 1024
    private const val MAX_ZIP_ENTRIES = 10_000

    fun isSafeAttachmentName(name: String): Boolean {
        if (name.isBlank()) return false
        if (name == "." || name.contains("..")) return false
        if ('/' in name || '\\' in name || '\u0000' in name) return false
        return true
    }

    fun encodeZip(payload: BackupPayload): ByteArray {
        val jsonBytes = encodeJson(payload).toByteArray(Charsets.UTF_8)
        if (jsonBytes.size > MAX_BACKUP_JSON_BYTES) {
            throw BackupFormatException("Backup metadata exceeds maximum supported size.")
        }
        var totalSize = jsonBytes.size.toLong()
        for ((name, data) in payload.images) {
            if (!isSafeAttachmentName(name)) {
                throw BackupFormatException("Unsafe attachment file name: $name")
            }
            totalSize += data.size.toLong()
            if (totalSize > MAX_TOTAL_UNCOMPRESSED_BYTES) {
                throw BackupFormatException("Backup payload exceeds maximum supported uncompressed size.")
            }
        }

        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            zos.putNextEntry(ZipEntry(BACKUP_JSON_ENTRY))
            zos.write(jsonBytes)
            zos.closeEntry()

            for (name in payload.images.keys.sorted()) {
                val data = payload.images.getValue(name)
                zos.putNextEntry(ZipEntry(ATTACHMENTS_PREFIX + name))
                zos.write(data)
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    fun decodeZip(zipBytes: ByteArray): Pair<BackupPayload, BackupSummary> {
        var backupJsonBytes: ByteArray? = null
        val images = LinkedHashMap<String, ByteArray>()
        var totalBytes = 0L
        var entryCount = 0

        try {
            ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    entryCount++
                    if (entryCount > MAX_ZIP_ENTRIES) {
                        throw BackupFormatException("Backup archive contains too many entries.")
                    }
                    val entryName = entry.name
                    if (entry.isDirectory) {
                        if (entryName != ATTACHMENTS_PREFIX) {
                            throw BackupFormatException("Unexpected or unsafe ZIP directory entry: $entryName")
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                        continue
                    }

                    when {
                        entryName == BACKUP_JSON_ENTRY -> {
                            if (backupJsonBytes != null) {
                                throw BackupFormatException("Backup archive contains duplicate $BACKUP_JSON_ENTRY.")
                            }
                            val remaining = MAX_TOTAL_UNCOMPRESSED_BYTES - totalBytes
                            val maxAllowed = minOf(MAX_BACKUP_JSON_BYTES.toLong(), remaining).toInt()
                            val bytes = readEntryBounded(zis, maxAllowed)
                            totalBytes += bytes.size
                            backupJsonBytes = bytes
                        }

                        entryName.startsWith(ATTACHMENTS_PREFIX) -> {
                            val fileName = entryName.removePrefix(ATTACHMENTS_PREFIX)
                            if (!isSafeAttachmentName(fileName)) {
                                throw BackupFormatException("Unsafe attachment entry name: $entryName")
                            }
                            if (fileName in images) {
                                throw BackupFormatException("Duplicate attachment entry: $entryName")
                            }
                            val remaining = (MAX_TOTAL_UNCOMPRESSED_BYTES - totalBytes)
                                .coerceAtMost(Int.MAX_VALUE.toLong())
                                .toInt()
                            val bytes = readEntryBounded(zis, remaining)
                            totalBytes += bytes.size
                            images[fileName] = bytes
                        }

                        else -> {
                            throw BackupFormatException("Unexpected or unsafe ZIP entry: $entryName")
                        }
                    }

                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        } catch (e: BackupFormatException) {
            throw e
        } catch (e: Exception) {
            throw BackupFormatException("Invalid or corrupted backup ZIP archive.", e)
        }

        val jsonBytes = backupJsonBytes
            ?: throw BackupFormatException("Backup archive is missing $BACKUP_JSON_ENTRY.")
        val payload = decodeJson(String(jsonBytes, Charsets.UTF_8), images)
        val summary = BackupSummary(
            projects = payload.projects.size,
            sources = payload.projectSources.size,
            conversations = payload.conversations.size,
            messages = payload.messages.size,
            customPresets = payload.customPresets.size,
            images = payload.images.size,
            exportedAt = payload.exportedAt,
        )
        return payload to summary
    }

    internal fun encodeJson(payload: BackupPayload): String {
        val root = JSONObject()
            .put("schemaVersion", payload.schemaVersion)
            .put("exportedAt", payload.exportedAt)
            .put("projects", JSONArray().apply { payload.projects.forEach { put(encodeProject(it)) } })
            .put("projectSources", JSONArray().apply { payload.projectSources.forEach { put(encodeProjectSource(it)) } })
            .put("conversations", JSONArray().apply { payload.conversations.forEach { put(encodeConversation(it)) } })
            .put("messages", JSONArray().apply { payload.messages.forEach { put(encodeMessage(it)) } })
            .put("attachments", JSONArray().apply { payload.attachments.forEach { put(encodeAttachment(it)) } })
            .put("customPresets", JSONArray(PresetsJson.encode(payload.customPresets)))
        payload.settings?.let { root.put("settings", encodeSettings(it)) }
        return root.toString()
    }

    internal fun decodeJson(json: String, images: Map<String, ByteArray> = emptyMap()): BackupPayload {
        val root = try {
            JSONObject(json)
        } catch (e: JSONException) {
            throw BackupFormatException("Invalid $BACKUP_JSON_ENTRY format.", e)
        }
        val schemaVersion = root.optIntOrNull("schemaVersion")
            ?.takeIf { it >= 1 }
            ?: throw BackupFormatException("Missing or invalid backup schemaVersion.")
        val exportedAt = root.optLongOrNull("exportedAt") ?: 0L

        val projects = root.optJSONArray("projects").mapObjects(::decodeProject)
        val projectSources = root.optJSONArray("projectSources").mapObjects(::decodeProjectSource)
        val conversations = root.optJSONArray("conversations").mapObjects(::decodeConversation)
        val messages = root.optJSONArray("messages").mapObjects(::decodeMessage)
        val attachments = root.optJSONArray("attachments").mapObjects(::decodeAttachment)
        val customPresets = root.optJSONArray("customPresets")?.let { PresetsJson.decode(it.toString()) } ?: emptyList()
        val settings = if (root.has("settings") && !root.isNull("settings")) {
            root.optJSONObject("settings")?.let(::decodeSettings)
        } else {
            null
        }

        return BackupPayload(
            schemaVersion = schemaVersion,
            exportedAt = exportedAt,
            projects = projects,
            projectSources = projectSources,
            conversations = conversations,
            messages = messages,
            attachments = attachments,
            customPresets = customPresets,
            settings = settings,
            images = images,
        )
    }

    private fun readEntryBounded(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var readTotal = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (n == 0) continue
            if (readTotal > maxBytes - n) {
                throw BackupFormatException("Backup archive exceeds maximum allowed uncompressed size.")
            }
            out.write(buf, 0, n)
            readTotal += n
        }
        return out.toByteArray()
    }

    private fun encodeProject(p: ProjectEntity): JSONObject = JSONObject()
        .put("id", p.id)
        .put("name", p.name)
        .put("description", p.description)
        .put("instructions", p.instructions)
        .put("createdAt", p.createdAt)
        .put("updatedAt", p.updatedAt)

    private fun decodeProject(o: JSONObject): ProjectEntity = ProjectEntity(
        id = o.optLongOrNull("id") ?: 0L,
        name = o.optStringOrNull("name").orEmpty(),
        description = o.optStringOrNull("description").orEmpty(),
        instructions = o.optStringOrNull("instructions").orEmpty(),
        createdAt = o.optLongOrNull("createdAt") ?: 0L,
        updatedAt = o.optLongOrNull("updatedAt") ?: 0L,
    )

    private fun encodeProjectSource(s: ProjectSourceEntity): JSONObject = JSONObject()
        .put("id", s.id)
        .put("projectId", s.projectId)
        .put("kind", s.kind)
        .put("title", s.title)
        .put("enabled", s.enabled)
        .put("truncated", s.truncated)
        .put("createdAt", s.createdAt)
        .put("updatedAt", s.updatedAt)
        .apply {
            s.text?.let { put("text", it) }
            s.path?.let { put("path", it) }
            s.sourceConversationId?.let { put("sourceConversationId", it) }
        }

    private fun decodeProjectSource(o: JSONObject): ProjectSourceEntity = ProjectSourceEntity(
        id = o.optLongOrNull("id") ?: 0L,
        projectId = o.optLongOrNull("projectId") ?: 0L,
        kind = o.optStringOrNull("kind") ?: ProjectSourceEntity.KIND_NOTE,
        title = o.optStringOrNull("title").orEmpty(),
        text = o.optStringOrNull("text"),
        path = o.optStringOrNull("path"),
        sourceConversationId = o.optLongOrNull("sourceConversationId"),
        enabled = o.optBooleanOrNull("enabled") ?: true,
        truncated = o.optBooleanOrNull("truncated") ?: false,
        createdAt = o.optLongOrNull("createdAt") ?: 0L,
        updatedAt = o.optLongOrNull("updatedAt") ?: 0L,
    )

    private fun encodeConversation(c: ConversationEntity): JSONObject = JSONObject()
        .put("id", c.id)
        .put("title", c.title)
        .put("mode", c.mode)
        .put("thinking", c.thinking)
        .put("webSearch", c.webSearch)
        .put("pinned", c.pinned)
        .put("preview", c.preview)
        .put("createdAt", c.createdAt)
        .put("updatedAt", c.updatedAt)
        .put("titleCustomized", c.titleCustomized)
        .put("titleAutoGenerated", c.titleAutoGenerated)
        .put("agentMode", c.agentMode)
        .put("codeInteractionMode", c.codeInteractionMode)
        .apply {
            c.presetId?.let { put("presetId", it) }
            c.projectId?.let { put("projectId", it) }
            c.workspaceId?.let { put("workspaceId", it) }
            c.reviewEditsOverride?.let { put("reviewEditsOverride", it) }
            c.compactedSummary?.let { put("compactedSummary", it) }
            c.compactedBeforeMessageId?.let { put("compactedBeforeMessageId", it) }
        }

    private fun decodeConversation(o: JSONObject): ConversationEntity = ConversationEntity(
        id = o.optLongOrNull("id") ?: 0L,
        title = o.optStringOrNull("title").orEmpty(),
        mode = NanoMode.parse(o.optStringOrNull("mode")).name,
        thinking = o.optBooleanOrNull("thinking") ?: false,
        webSearch = o.optBooleanOrNull("webSearch") ?: false,
        pinned = o.optBooleanOrNull("pinned") ?: false,
        presetId = o.optStringOrNull("presetId"),
        projectId = o.optLongOrNull("projectId"),
        preview = o.optStringOrNull("preview").orEmpty(),
        createdAt = o.optLongOrNull("createdAt") ?: 0L,
        updatedAt = o.optLongOrNull("updatedAt") ?: 0L,
        compactedSummary = o.optStringOrNull("compactedSummary"),
        compactedBeforeMessageId = o.optLongOrNull("compactedBeforeMessageId"),
        titleCustomized = o.optBooleanOrNull("titleCustomized") ?: false,
        titleAutoGenerated = o.optBooleanOrNull("titleAutoGenerated") ?: false,
        agentMode = o.optBooleanOrNull("agentMode") ?: false,
        workspaceId = o.optLongOrNull("workspaceId"),
        codeInteractionMode = o.optStringOrNull("codeInteractionMode") ?: "CODE",
        reviewEditsOverride = o.optBooleanOrNull("reviewEditsOverride"),
    )

    private fun encodeMessage(m: MessageEntity): JSONObject = JSONObject()
        .put("id", m.id)
        .put("conversationId", m.conversationId)
        .put("role", m.role)
        .put("text", m.text)
        .put("status", m.status)
        .put("createdAt", m.createdAt)
        .apply {
            m.thoughts?.let { put("thoughts", it) }
            m.error?.let { put("error", it) }
            m.modelLabel?.let { put("modelLabel", it) }
            m.elapsedMs?.let { put("elapsedMs", it) }
            m.sources?.let { put("sources", it) }
            m.searchQuery?.let { put("searchQuery", it) }
            m.actionCards?.let { put("actionCards", it) }
        }

    private fun decodeMessage(o: JSONObject): MessageEntity = MessageEntity(
        id = o.optLongOrNull("id") ?: 0L,
        conversationId = o.optLongOrNull("conversationId") ?: 0L,
        role = o.optStringOrNull("role") ?: MessageEntity.ROLE_USER,
        text = o.optStringOrNull("text").orEmpty(),
        thoughts = o.optStringOrNull("thoughts"),
        status = o.optStringOrNull("status") ?: MessageEntity.STATUS_DONE,
        error = o.optStringOrNull("error"),
        modelLabel = o.optStringOrNull("modelLabel"),
        elapsedMs = o.optLongOrNull("elapsedMs"),
        sources = o.optStringOrNull("sources"),
        searchQuery = o.optStringOrNull("searchQuery"),
        createdAt = o.optLongOrNull("createdAt") ?: 0L,
        actionCards = o.optStringOrNull("actionCards"),
    )

    private fun encodeAttachment(a: AttachmentEntity): JSONObject = JSONObject()
        .put("id", a.id)
        .put("messageId", a.messageId)
        .put("kind", a.kind)
        .put("name", a.name)
        .put("truncated", a.truncated)
        .put("createdAt", a.createdAt)
        .apply {
            a.path?.let { put("path", it) }
            a.text?.let { put("text", it) }
        }

    private fun decodeAttachment(o: JSONObject): AttachmentEntity = AttachmentEntity(
        id = o.optLongOrNull("id") ?: 0L,
        messageId = o.optLongOrNull("messageId") ?: 0L,
        kind = o.optStringOrNull("kind") ?: AttachmentEntity.KIND_DOCUMENT,
        name = o.optStringOrNull("name").orEmpty(),
        path = o.optStringOrNull("path"),
        text = o.optStringOrNull("text"),
        truncated = o.optBooleanOrNull("truncated") ?: false,
        createdAt = o.optLongOrNull("createdAt") ?: 0L,
    )

    private fun encodeSettings(s: BackupSettingsSnapshot): JSONObject = JSONObject()
        .put("defaultMode", s.defaultMode)
        .put("defaultThinking", s.defaultThinking)
        .put("systemPrompt", s.systemPrompt)
        .put("preferPreview", s.preferPreview)
        .put("defaultWebSearch", s.defaultWebSearch)
        .put("localToolsEnabled", s.localToolsEnabled)
        .put("urlFetchEnabled", s.urlFetchEnabled)
        .put("offlineWikiEnabled", s.offlineWikiEnabled)
        .put("deviceActionsEnabled", s.deviceActionsEnabled)
        .put("codeExecutionEnabled", s.codeExecutionEnabled)
        .put("autoTitleEnabled", s.autoTitleEnabled)
        .put("autoCompactEnabled", s.autoCompactEnabled)
        .put("speechLocaleTag", s.speechLocaleTag)
        .put("ttsRate", sanitizeBackupTtsRate(s.ttsRate).toDouble())
        .put("ttsVoiceName", s.ttsVoiceName)
        .put("ttsAutoSpeak", s.ttsAutoSpeak)
        .put("biometricLockEnabled", s.biometricLockEnabled)
        .put("sessionCacheEnabled", s.sessionCacheEnabled)
        .put("agentMaxCalls", sanitizeBackupAgentMaxCalls(s.agentMaxCalls))
        .put("agentSandboxTimeoutSec", sanitizeBackupAgentSandboxTimeoutSec(s.agentSandboxTimeoutSec))
        .put("miniAppAutoRunInline", s.miniAppAutoRunInline)
        .apply {
            sanitizeBackupTemperature(s.temperature)?.let { put("temperature", it.toDouble()) }
        }

    private fun decodeSettings(o: JSONObject): BackupSettingsSnapshot = BackupSettingsSnapshot(
        defaultMode = NanoMode.parse(o.optStringOrNull("defaultMode")).name,
        defaultThinking = o.optBooleanOrNull("defaultThinking") ?: false,
        systemPrompt = o.optStringOrNull("systemPrompt").orEmpty(),
        preferPreview = o.optBooleanOrNull("preferPreview") ?: true,
        temperature = sanitizeBackupTemperature(o.optFloatOrNull("temperature")),
        defaultWebSearch = o.optBooleanOrNull("defaultWebSearch") ?: false,
        localToolsEnabled = o.optBooleanOrNull("localToolsEnabled") ?: true,
        urlFetchEnabled = o.optBooleanOrNull("urlFetchEnabled") ?: true,
        offlineWikiEnabled = o.optBooleanOrNull("offlineWikiEnabled") ?: true,
        deviceActionsEnabled = o.optBooleanOrNull("deviceActionsEnabled") ?: false,
        codeExecutionEnabled = o.optBooleanOrNull("codeExecutionEnabled") ?: true,
        autoTitleEnabled = o.optBooleanOrNull("autoTitleEnabled") ?: true,
        autoCompactEnabled = o.optBooleanOrNull("autoCompactEnabled") ?: false,
        speechLocaleTag = o.optStringOrNull("speechLocaleTag").orEmpty(),
        ttsRate = sanitizeBackupTtsRate(o.optFloatOrNull("ttsRate") ?: 1.0f),
        ttsVoiceName = o.optStringOrNull("ttsVoiceName").orEmpty(),
        ttsAutoSpeak = o.optBooleanOrNull("ttsAutoSpeak") ?: false,
        biometricLockEnabled = o.optBooleanOrNull("biometricLockEnabled") ?: false,
        sessionCacheEnabled = o.optBooleanOrNull("sessionCacheEnabled") ?: true,
        agentMaxCalls = sanitizeBackupAgentMaxCalls(o.optIntOrNull("agentMaxCalls") ?: 14),
        agentSandboxTimeoutSec = sanitizeBackupAgentSandboxTimeoutSec(o.optIntOrNull("agentSandboxTimeoutSec") ?: 8),
        miniAppAutoRunInline = o.optBooleanOrNull("miniAppAutoRunInline") ?: true,
    )

    private inline fun <T> JSONArray?.mapObjects(transform: (JSONObject) -> T): List<T> {
        if (this == null || length() == 0) return emptyList()
        val out = ArrayList<T>(length())
        for (i in 0 until length()) {
            val obj = optJSONObject(i) ?: continue
            out += transform(obj)
        }
        return out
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

    private fun JSONObject.optIntOrNull(key: String): Int? {
        if (!has(key) || isNull(key)) return null
        return when (val raw = opt(key)) {
            is Number -> {
                val d = raw.toDouble()
                if (d.isFinite()) d.toInt() else null
            }
            is String -> raw.toIntOrNull()
            else -> null
        }
    }

    private fun JSONObject.optFloatOrNull(key: String): Float? {
        if (!has(key) || isNull(key)) return null
        val parsed = when (val raw = opt(key)) {
            is Number -> raw.toFloat()
            is String -> raw.toFloatOrNull()
            else -> null
        }
        return parsed?.takeIf { it.isFinite() }
    }

    private fun JSONObject.optBooleanOrNull(key: String): Boolean? {
        if (!has(key) || isNull(key)) return null
        return when (val raw = opt(key)) {
            is Boolean -> raw
            is String -> raw.toBooleanStrictOrNull()
            else -> null
        }
    }
}
