package dev.nanochat.code.workspace

data class WorkspaceFileEntry(
    val path: String,
    val isDirectory: Boolean = false,
    val sizeBytes: Long = 0L,
    val lastModified: Long = 0L,
)

data class GrepMatch(
    val path: String,
    val lineNumber: Int,
    val lineText: String,
)

/**
 * Unified abstraction over managed in-app project workspaces, linked SAF folders on device
 * storage, and in-memory test/ephemeral workspaces.
 */
interface CodeWorkspaceBackend {
    val workspaceId: Long
    val displayName: String
    val isExternalSaf: Boolean

    suspend fun listFiles(
        prefix: String = "",
        includeIgnored: Boolean = false,
        maxEntries: Int = 500,
    ): List<WorkspaceFileEntry>

    suspend fun readFile(path: String): String?

    suspend fun writeFile(path: String, content: String)

    suspend fun deleteFile(path: String): Boolean

    suspend fun exists(path: String): Boolean

    suspend fun readAllTextFiles(
        maxFiles: Int = 64,
        maxFileChars: Int = 65_536,
    ): Map<String, String>

    suspend fun findFiles(
        pattern: String,
        maxMatches: Int = 60,
    ): List<String>

    suspend fun grepFiles(
        query: String,
        pathPrefix: String = "",
        isRegex: Boolean = false,
        maxMatches: Int = 40,
    ): List<GrepMatch>

    suspend fun workspaceSummary(
        maxEntries: Int = 60,
        maxChars: Int = 2_400,
    ): String

    suspend fun exportZip(): ByteArray

    suspend fun importZip(zipBytes: ByteArray): Int
}
