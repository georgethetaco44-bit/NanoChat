package dev.nanochat.ai.wiki

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Manages the lifecycle, SAF import, validation, and querying of the on-device offline
 * Wikipedia SQLite database stored in the app's wiki directory.
 */
class WikiStore(private val context: Context) : WikiSearchEngine {

    private val mutex = Mutex()
    @Volatile private var activeDb: WikiDatabase? = null

    private val _status = MutableStateFlow<WikiStatus>(WikiStatus.NotInstalled)
    val status: StateFlow<WikiStatus> = _status.asStateFlow()

    val wikiDir: File
        get() = context.getExternalFilesDir("wiki") ?: File(context.filesDir, "wiki")

    val canonicalFile: File
        get() = File(wikiDir, CANONICAL_FILE_NAME)

    val adbPushPath: String
        get() = canonicalFile.absolutePath

    override val isAvailable: Boolean
        get() = status.value is WikiStatus.Ready && activeDb?.isAvailable == true

    /** Scans the wiki directory, validates any installed database, and updates [status]. */
    suspend fun refresh(): WikiStatus = withContext(Dispatchers.IO) {
        mutex.withLock {
            closeActiveLocked()
            val candidate = findDatabaseFile()
            if (candidate == null) {
                _status.value = WikiStatus.NotInstalled
                return@withLock _status.value
            }
            val db = WikiDatabase(candidate)
            val result = runCatching {
                val info = db.inspect()
                activeDb = db
                WikiStatus.Ready(info)
            }.getOrElse { e ->
                runCatching { db.close() }
                WikiStatus.Invalid(e.message ?: "Unreadable Wikipedia database file.")
            }
            _status.value = result
            result
        }
    }

    /** Copies and validates an offline Wikipedia `.db` file selected via Android's document picker. */
    suspend fun importFromUri(uri: Uri): WikiStatus = withContext(Dispatchers.IO) {
        mutex.withLock {
            val dir = wikiDir
            if (!dir.exists() && !dir.mkdirs()) {
                val err = WikiStatus.Invalid("Couldn't create wiki directory.")
                _status.value = err
                return@withLock err
            }
            val tmpFile = File(dir, "$CANONICAL_FILE_NAME.tmp")
            val totalBytes = queryUriSize(uri)
            _status.value = WikiStatus.Importing(0L, totalBytes)

            try {
                val input = context.contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Couldn't open the selected file.")
                input.use { stream ->
                    FileOutputStream(tmpFile).use { out ->
                        val buf = ByteArray(COPY_BUFFER_BYTES)
                        var copied = 0L
                        var lastEmitBytes = 0L
                        while (true) {
                            val n = stream.read(buf)
                            if (n < 0) break
                            if (n == 0) continue
                            out.write(buf, 0, n)
                            copied += n
                            if (copied - lastEmitBytes >= PROGRESS_STEP_BYTES) {
                                lastEmitBytes = copied
                                _status.value = WikiStatus.Importing(copied, maxOf(totalBytes, copied))
                            }
                        }
                        out.fd.sync()
                        _status.value = WikiStatus.Importing(copied, maxOf(totalBytes, copied))
                    }
                }

                // Validate temporary file before replacing any existing DB.
                val probeDb = WikiDatabase(tmpFile)
                val info = try {
                    probeDb.inspect()
                } finally {
                    runCatching { probeDb.close() }
                }

                closeActiveLocked()
                for (existing in listDbFiles()) {
                    if (existing != canonicalFile) existing.delete()
                }
                if (canonicalFile.exists() && !canonicalFile.delete()) {
                    throw IllegalStateException("Couldn't replace existing Wikipedia database.")
                }
                if (!tmpFile.renameTo(canonicalFile)) {
                    throw IllegalStateException("Couldn't finalize Wikipedia database file.")
                }

                val liveDb = WikiDatabase(canonicalFile)
                val liveInfo = liveDb.inspect()
                activeDb = liveDb
                val ready = WikiStatus.Ready(liveInfo.copy(articleCount = info.articleCount))
                _status.value = ready
                ready
            } catch (e: CancellationException) {
                tmpFile.delete()
                refreshLockedAfterFailure()
                throw e
            } catch (e: Exception) {
                tmpFile.delete()
                val invalid = WikiStatus.Invalid(e.message ?: "Failed to import Wikipedia database.")
                _status.value = invalid
                invalid
            }
        }
    }

    /** Deletes any installed offline Wikipedia database files and updates [status]. */
    suspend fun remove() = withContext(Dispatchers.IO) {
        mutex.withLock {
            closeActiveLocked()
            for (file in listDbFiles()) {
                runCatching { file.delete() }
            }
            File(wikiDir, "$CANONICAL_FILE_NAME.tmp").delete()
            _status.value = WikiStatus.NotInstalled
        }
    }

    override suspend fun search(query: String, limit: Int): List<WikiSearchHit> {
        val db = activeDb ?: return emptyList()
        return db.search(query, limit)
    }

    override suspend fun readArticle(
        title: String,
        section: String?,
        offsetChars: Int,
        maxChars: Int,
    ): WikiArticlePage? {
        val db = activeDb ?: return null
        return db.readArticle(title, section, offsetChars, maxChars)
    }

    private fun closeActiveLocked() {
        val old = activeDb
        activeDb = null
        runCatching { old?.close() }
    }

    private suspend fun refreshLockedAfterFailure() {
        val candidate = findDatabaseFile()
        if (candidate == null) {
            _status.value = WikiStatus.NotInstalled
            return
        }
        val db = WikiDatabase(candidate)
        _status.value = runCatching {
            val info = db.inspect()
            activeDb = db
            WikiStatus.Ready(info)
        }.getOrElse { e ->
            runCatching { db.close() }
            WikiStatus.Invalid(e.message ?: "Unreadable Wikipedia database file.")
        }
    }

    private fun findDatabaseFile(): File? {
        if (canonicalFile.isFile) return canonicalFile
        return listDbFiles().firstOrNull()
    }

    private fun listDbFiles(): List<File> {
        val dir = wikiDir
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles()
            ?.filter { f ->
                f.isFile && (f.name.endsWith(".db", ignoreCase = true) || f.name.endsWith(".sqlite", ignoreCase = true))
            }
            ?.sortedBy { it.name }
            .orEmpty()
    }

    private fun queryUriSize(uri: Uri): Long =
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.SIZE)
                if (idx >= 0 && c.moveToFirst() && !c.isNull(idx)) c.getLong(idx) else -1L
            } ?: -1L
        }.getOrDefault(-1L)

    companion object {
        const val CANONICAL_FILE_NAME = "enwiki-nano.db"
        private const val COPY_BUFFER_BYTES = 256 * 1024
        private const val PROGRESS_STEP_BYTES = 2L * 1024 * 1024
    }
}
