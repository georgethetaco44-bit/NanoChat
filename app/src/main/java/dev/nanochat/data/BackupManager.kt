package dev.nanochat.data

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import dev.nanochat.settings.BUILT_IN_IDS
import dev.nanochat.settings.PresetStore
import dev.nanochat.settings.SettingsStore
import dev.nanochat.widget.NanoWidget
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

sealed interface BackupInspectResult {
    data class Encrypted(val rawBytes: ByteArray) : BackupInspectResult
    data class Ready(val payload: BackupPayload, val summary: BackupSummary) : BackupInspectResult
}

/**
 * Coordinates exporting and restoring full NanoChat backups (projects, notebook sources,
 * conversations, messages, attachments + image files, custom presets, and non-secret settings).
 */
class BackupManager(
    private val context: Context,
    private val db: ChatDatabase,
    private val settingsStore: SettingsStore,
    private val presetStore: PresetStore,
    private val attachments: AttachmentStore,
) {
    suspend fun exportToUri(uri: Uri, passphrase: String?): BackupSummary = withContext(Dispatchers.IO) {
        val projects = db.projectDao().allProjects()
        val rawSources = db.projectDao().allSources()
        val conversations = db.dao().allConversations()
        val messages = db.dao().allMessages()
        val rawAttachments = db.dao().allAttachments()
        val customPresets = presetStore.current().filterNot { it.builtIn }
        val settingsSnapshot = BackupSettingsSnapshot.fromSettings(settingsStore.current())

        val images = LinkedHashMap<String, ByteArray>()
        var totalImageBytes = 0L

        fun collectImage(storedPath: String?) {
            if (storedPath.isNullOrBlank()) return
            val resolved = File(AttachmentStore.resolvePath(context, storedPath))
            val fileName = resolved.name
            if (!BackupFormat.isSafeAttachmentName(fileName) || fileName in images || !resolved.isFile) return
            val length = resolved.length()
            if (totalImageBytes + length > BackupFormat.MAX_TOTAL_UNCOMPRESSED_BYTES) {
                throw BackupFormatException("Backup images exceed maximum supported archive size.")
            }
            val bytes = resolved.readBytes()
            totalImageBytes += bytes.size
            images[fileName] = bytes
        }

        rawAttachments.forEach { collectImage(it.path) }
        rawSources.forEach { collectImage(it.path) }

        val normalizedAttachments = rawAttachments.map { att ->
            if (att.path == null) att else att.copy(path = normalizeStoredPath(att.path))
        }
        val normalizedSources = rawSources.map { src ->
            if (src.path == null) src else src.copy(path = normalizeStoredPath(src.path))
        }

        val exportedAt = System.currentTimeMillis()
        val payload = BackupPayload(
            schemaVersion = BackupFormat.SCHEMA_VERSION,
            exportedAt = exportedAt,
            projects = projects,
            projectSources = normalizedSources,
            conversations = conversations,
            messages = messages,
            attachments = normalizedAttachments,
            customPresets = customPresets,
            settings = settingsSnapshot,
            images = images,
        )

        val zipBytes = BackupFormat.encodeZip(payload)
        val outputBytes = if (!passphrase.isNullOrBlank()) {
            BackupCrypto.encrypt(zipBytes, passphrase)
        } else {
            zipBytes
        }

        val stream = context.contentResolver.openOutputStream(uri)
            ?: throw IOException("Couldn't open destination file for backup.")
        stream.use { out ->
            out.write(outputBytes)
            out.flush()
        }

        BackupSummary(
            projects = projects.size,
            sources = normalizedSources.size,
            conversations = conversations.size,
            messages = messages.size,
            customPresets = customPresets.size,
            images = images.size,
            exportedAt = exportedAt,
        )
    }

    suspend fun inspectUri(uri: Uri): BackupInspectResult = withContext(Dispatchers.IO) {
        val stream = context.contentResolver.openInputStream(uri)
            ?: throw IOException("Couldn't open backup file.")
        val (bytes, truncated) = stream.use {
            AttachmentStore.readBoundedBytes(it, BackupFormat.MAX_TOTAL_UNCOMPRESSED_BYTES)
        }
        if (truncated) {
            throw BackupFormatException("Backup file exceeds maximum supported size (100 MB).")
        }
        if (bytes.isEmpty()) {
            throw BackupFormatException("Backup file is empty.")
        }
        if (BackupCrypto.isEncrypted(bytes)) {
            BackupInspectResult.Encrypted(bytes)
        } else {
            val (payload, summary) = BackupFormat.decodeZip(bytes)
            BackupInspectResult.Ready(payload, summary)
        }
    }

    suspend fun decryptAndInspect(bytes: ByteArray, passphrase: String): Pair<BackupPayload, BackupSummary> =
        withContext(Dispatchers.Default) {
            val zipBytes = BackupCrypto.decrypt(bytes, passphrase)
            BackupFormat.decodeZip(zipBytes)
        }

    suspend fun restore(payload: BackupPayload): BackupSummary = withContext(Dispatchers.IO) {
        val attachmentsDir = AttachmentStore.attachmentsDir(context).apply { mkdirs() }
        for ((name, bytes) in payload.images) {
            if (!BackupFormat.isSafeAttachmentName(name)) {
                throw BackupFormatException("Unsafe attachment file name in backup: $name")
            }
            File(attachmentsDir, name).writeBytes(bytes)
        }

        val projectIds = payload.projects.mapTo(HashSet()) { it.id }
        val validConversations = payload.conversations.map { conv ->
            val pid = conv.projectId
            if (pid != null && pid !in projectIds) conv.copy(projectId = null) else conv
        }
        val convIds = validConversations.mapTo(HashSet()) { it.id }
        val validMessages = payload.messages.filter { it.conversationId in convIds }
        val msgIds = validMessages.mapTo(HashSet()) { it.id }

        val validAttachments = payload.attachments
            .filter { it.messageId in msgIds }
            .map { att ->
                if (att.path == null) att else att.copy(path = normalizeStoredPath(att.path))
            }
        val validSources = payload.projectSources
            .filter { src ->
                src.projectId in projectIds &&
                    (src.sourceConversationId == null || src.sourceConversationId in convIds)
            }
            .map { src ->
                if (src.path == null) src else src.copy(path = normalizeStoredPath(src.path))
            }

        db.withTransaction {
            db.dao().clearAllConversations()
            db.projectDao().clearAllProjects()
            if (payload.projects.isNotEmpty()) db.projectDao().insertProjects(payload.projects)
            if (validConversations.isNotEmpty()) db.dao().insertConversations(validConversations)
            if (validMessages.isNotEmpty()) db.dao().insertMessages(validMessages)
            if (validAttachments.isNotEmpty()) db.dao().insertAttachmentsReplace(validAttachments)
            if (validSources.isNotEmpty()) db.projectDao().insertSourcesReplace(validSources)
        }
        db.rebuildFts()

        val validCustomPresets = payload.customPresets
            .filter { !it.builtIn && it.id.trim().isNotEmpty() && it.name.trim().isNotEmpty() && it.id.trim() !in BUILT_IN_IDS }
            .distinctBy { it.id.trim() }
        presetStore.replaceAllCustom(validCustomPresets)

        payload.settings?.let { snapshot ->
            settingsStore.restoreNonSecretSettings(snapshot.toSettings())
        }

        val referencedPaths = buildSet {
            validAttachments.mapNotNullTo(this) { it.path }
            validSources.mapNotNullTo(this) { it.path }
        }
        attachments.pruneOrphans(referencedPaths, minAgeMs = 0L)
        runCatching { NanoWidget.refresh(context) }

        BackupSummary(
            projects = payload.projects.size,
            sources = validSources.size,
            conversations = validConversations.size,
            messages = validMessages.size,
            customPresets = validCustomPresets.size,
            images = payload.images.size,
            exportedAt = payload.exportedAt,
        )
    }

    private fun normalizeStoredPath(storedPath: String?): String? {
        if (storedPath.isNullOrBlank()) return null
        val candidate = storedPath.substringAfterLast('/').substringAfterLast('\\')
        return candidate.takeIf { BackupFormat.isSafeAttachmentName(it) }
    }
}
