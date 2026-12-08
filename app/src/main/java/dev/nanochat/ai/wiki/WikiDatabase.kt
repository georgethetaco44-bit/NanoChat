package dev.nanochat.ai.wiki

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READONLY
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Read-only SQLite FTS5 query engine for the offline English Wikipedia database (`schema_version = 1`).
 */
class WikiDatabase(
    private val dbFile: File,
    private val driver: SQLiteDriver = BundledSQLiteDriver(),
) : WikiSearchEngine, AutoCloseable {

    private val mutex = Mutex()
    @Volatile private var connection: SQLiteConnection? = null
    @Volatile private var closed = false

    override val isAvailable: Boolean
        get() = !closed && dbFile.isFile && dbFile.length() > 0L

    /** Validates schema tables & metadata and returns [WikiDbInfo]. */
    suspend fun inspect(): WikiDbInfo = withConn { conn ->
        val tables = HashSet<String>()
        conn.prepare("SELECT name FROM sqlite_master WHERE type IN ('table', 'view')").use { stmt ->
            while (stmt.step()) {
                tables += stmt.getText(0)
            }
        }
        val missing = REQUIRED_TABLES.filterNot { it in tables }
        if (missing.isNotEmpty()) {
            throw IllegalStateException("Invalid Wikipedia database: missing tables ${missing.joinToString(", ")}.")
        }

        val meta = HashMap<String, String>()
        conn.prepare("SELECT key, value FROM meta").use { stmt ->
            while (stmt.step()) {
                meta[stmt.getText(0)] = stmt.getText(1)
            }
        }
        val schemaVersion = meta["schema_version"]?.toIntOrNull()
        if (schemaVersion != EXPECTED_SCHEMA_VERSION) {
            throw IllegalStateException(
                "Unsupported Wikipedia schema version '${meta["schema_version"] ?: "missing"}' (expected $EXPECTED_SCHEMA_VERSION)."
            )
        }

        val articleCount = meta["article_count"]?.toLongOrNull() ?: queryCount(conn, "SELECT COUNT(*) FROM articles")
        val redirectCount = meta["redirect_count"]?.toLongOrNull() ?: queryCount(conn, "SELECT COUNT(*) FROM redirects")

        WikiDbInfo(
            fileName = dbFile.name,
            fileSizeBytes = dbFile.length(),
            schemaVersion = schemaVersion,
            articleCount = articleCount,
            redirectCount = redirectCount,
            builtAt = meta["built_at"].orEmpty(),
            sourceDump = meta["source_dump"].orEmpty(),
            ftsDetail = meta["fts_detail"].orEmpty(),
        )
    }

    override suspend fun search(query: String, limit: Int): List<WikiSearchHit> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        val clampedLimit = limit.coerceIn(1, MAX_SEARCH_LIMIT)
        val candidateCap = maxOf(clampedLimit * 4, 25)
        val normQuery = normalizeWikiTitle(trimmed)
        val plan = WikiQueryBuilder.buildQueryPlan(trimmed)

        return withConn { conn ->
            val candidates = LinkedHashMap<Long, CandidateRow>()

            // 1. Exact title match in articles
            findExactArticleCandidate(conn, normQuery)?.let { row ->
                candidates[row.id] = row.copy(exactPriority = 2)
            }

            // 2. Exact match in redirects
            if (candidates.isEmpty()) {
                findExactRedirectCandidate(conn, normQuery)?.let { row ->
                    candidates[row.id] = row.copy(exactPriority = 1)
                }
            }

            // 3. Progressive FTS5 BM25 search
            val ftsQueries = listOfNotNull(
                plan.strictAndQuery,
                plan.contentAndQuery,
                plan.relaxedOrQuery,
            ).distinct()

            for (matchExpr in ftsQueries) {
                if (candidates.size >= candidateCap) break
                val remaining = candidateCap - candidates.size
                runCatching {
                    queryFtsCandidates(conn, matchExpr, remaining + 10)
                }.getOrNull()?.forEach { row ->
                    val existing = candidates[row.id]
                    if (existing == null) {
                        candidates[row.id] = row
                    } else if (row.rankScore < existing.rankScore) {
                        candidates[row.id] = existing.copy(rankScore = row.rankScore)
                    }
                }
            }

            if (candidates.isEmpty()) return@withConn emptyList()

            val ranked = candidates.values.sortedWith { a, b ->
                val exactCmp = b.exactPriority.compareTo(a.exactPriority)
                if (exactCmp != 0) exactCmp
                else combinedScore(a, normQuery).compareTo(combinedScore(b, normQuery))
            }.take(clampedLimit)

            ranked.map { row ->
                val bodyText = runCatching { WikiCodec.decompress(row.bodyZlib) }.getOrDefault("")
                val preferLead = row.exactPriority > 0 || normalizeWikiTitle(row.title) == normQuery
                val snippet = WikiSnippetExtractor.extract(
                    lead = row.lead,
                    body = bodyText,
                    keywords = plan.keywords,
                    preferLead = preferLead,
                )
                WikiSearchHit(
                    articleId = row.id,
                    title = row.title,
                    url = wikiArticleUrl(row.title),
                    snippet = snippet,
                    sections = WikiArticleParser.parseSectionsJson(row.sectionsJson),
                    wordCount = row.wordCount,
                    popularity = row.popularity,
                    score = -combinedScore(row, normQuery),
                    matchedRedirect = row.matchedRedirect,
                )
            }
        }
    }

    override suspend fun readArticle(
        title: String,
        section: String?,
        offsetChars: Int,
        maxChars: Int,
    ): WikiArticlePage? {
        val trimmed = title.trim()
        if (trimmed.isEmpty()) return null
        val normTitle = normalizeWikiTitle(trimmed)

        return withConn { conn ->
            var resolvedFromRedirect: String? = null
            var article = loadArticleByNormTitle(conn, normTitle)

            if (article == null) {
                val redirectHit = loadArticleByRedirect(conn, normTitle)
                if (redirectHit != null) {
                    article = redirectHit.first
                    resolvedFromRedirect = redirectHit.second
                }
            }

            if (article == null) {
                val titleQuery = WikiQueryBuilder.buildQueryPlan(trimmed).titlePrefixQuery
                if (titleQuery != null) {
                    article = runCatching { loadTopArticleByFtsTitle(conn, titleQuery) }.getOrNull()
                }
            }

            val loaded = article ?: return@withConn null
            val bodyText = WikiCodec.decompress(loaded.bodyZlib)
            val sectionsList = WikiArticleParser.parseSectionsJson(loaded.sectionsJson)
            val requested = section?.trim()?.takeIf { it.isNotEmpty() }
            val extracted = WikiArticleParser.extractSection(bodyText, requested)

            if (requested != null && !extracted.found) {
                return@withConn WikiArticlePage(
                    title = loaded.title,
                    url = wikiArticleUrl(loaded.title),
                    section = requested,
                    sectionFound = false,
                    sections = sectionsList,
                    content = "",
                    totalChars = 0,
                    offsetChars = 0,
                    hasMore = false,
                    nextOffset = null,
                    wordCount = loaded.wordCount,
                    resolvedFromRedirect = resolvedFromRedirect,
                )
            }

            val slice = WikiArticleParser.sliceWithBoundary(extracted.text, offsetChars, maxChars)
            WikiArticlePage(
                title = loaded.title,
                url = wikiArticleUrl(loaded.title),
                section = extracted.resolvedName,
                sectionFound = true,
                sections = sectionsList,
                content = slice.content,
                totalChars = slice.totalChars,
                offsetChars = slice.offsetChars,
                hasMore = slice.hasMore,
                nextOffset = slice.nextOffset,
                wordCount = loaded.wordCount,
                resolvedFromRedirect = resolvedFromRedirect,
            )
        }
    }

    override fun close() {
        closed = true
        val conn = connection
        connection = null
        runCatching { conn?.close() }
    }

    private suspend fun <T> withConn(block: (SQLiteConnection) -> T): T =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                check(!closed) { "WikiDatabase is closed." }
                val conn = ensureConnectionLocked()
                block(conn)
            }
        }

    private fun ensureConnectionLocked(): SQLiteConnection {
        connection?.let { return it }
        if (!dbFile.isFile) {
            throw IllegalStateException("Wikipedia database file not found: ${dbFile.absolutePath}")
        }
        val opened = if (driver is BundledSQLiteDriver) {
            driver.open(dbFile.absolutePath, SQLITE_OPEN_READONLY)
        } else {
            driver.open(dbFile.absolutePath)
        }
        try {
            execPragma(opened, "PRAGMA query_only = ON")
            execPragma(opened, "PRAGMA cache_size = -16384")
            execPragma(opened, "PRAGMA temp_store = MEMORY")
            runCatching { execPragma(opened, "PRAGMA mmap_size = 268435456") }
        } catch (e: Exception) {
            runCatching { opened.close() }
            throw e
        }
        connection = opened
        return opened
    }

    private fun execPragma(conn: SQLiteConnection, sql: String) {
        conn.prepare(sql).use { it.step() }
    }

    private fun queryCount(conn: SQLiteConnection, sql: String): Long =
        conn.prepare(sql).use { stmt ->
            if (stmt.step()) stmt.getLong(0) else 0L
        }

    private fun findExactArticleCandidate(conn: SQLiteConnection, normTitle: String): CandidateRow? =
        conn.prepare(
            """
            SELECT id, title, lead, sections, body_zlib, word_count, popularity
            FROM articles
            WHERE normalized_title = ?
            LIMIT 1
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindText(1, normTitle)
            if (!stmt.step()) null
            else readCandidateRow(stmt, rankScore = -50.0, matchedRedirect = null)
        }

    private fun findExactRedirectCandidate(conn: SQLiteConnection, normTitle: String): CandidateRow? =
        conn.prepare(
            """
            SELECT a.id, a.title, a.lead, a.sections, a.body_zlib, a.word_count, a.popularity, r.display_title
            FROM redirects r
            JOIN articles a ON a.id = r.article_id
            WHERE r.normalized_title = ?
            LIMIT 1
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindText(1, normTitle)
            if (!stmt.step()) null
            else readCandidateRow(stmt, rankScore = -40.0, matchedRedirect = stmt.getText(7))
        }

    private fun queryFtsCandidates(conn: SQLiteConnection, matchExpr: String, limit: Int): List<CandidateRow> {
        val out = mutableListOf<CandidateRow>()
        conn.prepare(
            """
            SELECT a.id, a.title, a.lead, a.sections, a.body_zlib, a.word_count, a.popularity,
                   bm25(articles_fts, 10.0, 6.0, 3.0, 1.0) AS rank_score
            FROM articles_fts
            JOIN articles a ON a.id = articles_fts.rowid
            WHERE articles_fts MATCH ?
            ORDER BY rank_score ASC
            LIMIT ?
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindText(1, matchExpr)
            stmt.bindLong(2, limit.toLong())
            while (stmt.step()) {
                out += readCandidateRow(stmt, rankScore = stmt.getDouble(7), matchedRedirect = null)
            }
        }
        return out
    }

    private fun loadArticleByNormTitle(conn: SQLiteConnection, normTitle: String): LoadedArticle? =
        conn.prepare(
            """
            SELECT id, title, sections, body_zlib, word_count
            FROM articles
            WHERE normalized_title = ?
            LIMIT 1
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindText(1, normTitle)
            if (!stmt.step()) null else readLoadedArticle(stmt)
        }

    private fun loadArticleByRedirect(conn: SQLiteConnection, normTitle: String): Pair<LoadedArticle, String>? =
        conn.prepare(
            """
            SELECT a.id, a.title, a.sections, a.body_zlib, a.word_count, r.display_title
            FROM redirects r
            JOIN articles a ON a.id = r.article_id
            WHERE r.normalized_title = ?
            LIMIT 1
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindText(1, normTitle)
            if (!stmt.step()) null else readLoadedArticle(stmt) to stmt.getText(5)
        }

    private fun loadTopArticleByFtsTitle(conn: SQLiteConnection, titleQuery: String): LoadedArticle? =
        conn.prepare(
            """
            SELECT a.id, a.title, a.sections, a.body_zlib, a.word_count
            FROM articles_fts
            JOIN articles a ON a.id = articles_fts.rowid
            WHERE articles_fts MATCH ?
            ORDER BY bm25(articles_fts, 10.0, 6.0, 3.0, 1.0) ASC, a.popularity DESC
            LIMIT 1
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindText(1, titleQuery)
            if (!stmt.step()) null else readLoadedArticle(stmt)
        }

    private fun readCandidateRow(
        stmt: SQLiteStatement,
        rankScore: Double,
        matchedRedirect: String?,
    ): CandidateRow = CandidateRow(
        id = stmt.getLong(0),
        title = stmt.getText(1),
        lead = stmt.getText(2),
        sectionsJson = stmt.getText(3),
        bodyZlib = stmt.getBlob(4),
        wordCount = stmt.getLong(5).toInt(),
        popularity = stmt.getDouble(6),
        rankScore = rankScore,
        matchedRedirect = matchedRedirect,
    )

    private fun readLoadedArticle(stmt: SQLiteStatement): LoadedArticle = LoadedArticle(
        id = stmt.getLong(0),
        title = stmt.getText(1),
        sectionsJson = stmt.getText(2),
        bodyZlib = stmt.getBlob(3),
        wordCount = stmt.getLong(4).toInt(),
    )

    /** Lower score is better (SQLite BM25 is negative for stronger matches). */
    private fun combinedScore(row: CandidateRow, normQuery: String): Double {
        val normTitle = normalizeWikiTitle(row.title)
        val prefixBoost = when {
            normTitle == normQuery -> 6.0
            normTitle.startsWith(normQuery) -> 2.5
            else -> 0.0
        }
        return row.rankScore - (row.popularity * 1.5) - prefixBoost
    }

    private data class CandidateRow(
        val id: Long,
        val title: String,
        val lead: String,
        val sectionsJson: String,
        val bodyZlib: ByteArray,
        val wordCount: Int,
        val popularity: Double,
        val rankScore: Double,
        val matchedRedirect: String? = null,
        val exactPriority: Int = 0,
    )

    private data class LoadedArticle(
        val id: Long,
        val title: String,
        val sectionsJson: String,
        val bodyZlib: ByteArray,
        val wordCount: Int,
    )

    companion object {
        const val EXPECTED_SCHEMA_VERSION = 1
        const val MAX_SEARCH_LIMIT = 8
        private val REQUIRED_TABLES = listOf("meta", "articles", "redirects", "articles_fts")
    }
}
