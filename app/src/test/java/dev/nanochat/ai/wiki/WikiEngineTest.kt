package dev.nanochat.ai.wiki

import dev.nanochat.ui.common.extractWikipediaTitleFromUrl
import java.io.File
import java.sql.DriverManager
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WikiEngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun codecRoundTripsUnicodeAndRejectsCorruptData() {
        val sample = "Ada Lovelace (née Byron) wrote notes on Babbage's Analytical Engine — 1843.\n\n## Section\nBody text."
        val compressed = WikiCodec.compress(sample)
        assertTrue(compressed.isNotEmpty())
        assertEquals(sample, WikiCodec.decompress(compressed))
        assertEquals("", WikiCodec.decompress(ByteArray(0)))

        assertThrows(IllegalStateException::class.java) {
            WikiCodec.decompress(byteArrayOf(1, 2, 3, 4, 5))
        }
    }

    @Test
    fun queryBuilderSanitizesSyntaxPreservesPhrasesAndBuildsFallbacks() {
        val plan = WikiQueryBuilder.buildQueryPlan("""who invented "Bell Labs" transistor* OR NOT (1947)?""")
        assertEquals(""""bell labs" "who" "invented" "transistor" "or" "not" "1947"""", plan.strictAndQuery)
        assertEquals(""""bell labs" "invented" "transistor" "1947"""", plan.contentAndQuery)
        assertEquals(""""bell" OR "labs" OR "invented" OR "transistor" OR "1947"""", plan.relaxedOrQuery)
        assertEquals("""title : ("bell" "labs" "invented" "transistor" "1947")""", plan.titlePrefixQuery)
        assertEquals(listOf("bell", "labs", "invented", "transistor", "1947"), plan.keywords)

        val stopOnly = WikiQueryBuilder.buildQueryPlan("what is the")
        assertEquals(""""what" "is" "the"""", stopOnly.strictAndQuery)
        assertNull(stopOnly.contentAndQuery)
        assertNull(stopOnly.relaxedOrQuery)
    }

    @Test
    fun articleParserExtractsSectionsAndPaginatesOnCleanBoundaries() {
        val body = """
            A transistor is a semiconductor device used to amplify or switch electrical signals.

            ## History
            Early point-contact work happened in 1947.

            ### Bell Labs
            John Bardeen and Walter Brattain built the first working prototype.

            ## Operation
            A small current at the base controls a larger current between collector and emitter.
        """.trimIndent()

        assertEquals(listOf("History", "Bell Labs", "Operation"), WikiArticleParser.parseSectionsJson("""["History","Bell Labs","Operation"]"""))

        val lead = WikiArticleParser.extractSection(body, "lead")
        assertTrue(lead.found)
        assertEquals("Lead", lead.resolvedName)
        assertTrue(lead.text.startsWith("A transistor"))
        assertFalse(lead.text.contains("## History"))

        val history = WikiArticleParser.extractSection(body, "history")
        assertTrue(history.found)
        assertEquals("History", history.resolvedName)
        assertTrue(history.text.contains("### Bell Labs"))
        assertFalse(history.text.contains("## Operation"))

        val sub = WikiArticleParser.extractSection(body, "Bell")
        assertTrue(sub.found)
        assertEquals("Bell Labs", sub.resolvedName)
        assertFalse(sub.text.contains("## Operation"))

        val missing = WikiArticleParser.extractSection(body, "Quantum Teleportation")
        assertFalse(missing.found)

        val longText = "Sentence one explains the basics. Sentence two adds context.\n\nSentence three begins paragraph two with more details."
        val page1 = WikiArticleParser.sliceWithBoundary(longText, offsetChars = 0, maxChars = 75)
        assertTrue(page1.hasMore)
        assertNotNull(page1.nextOffset)
        val page2 = WikiArticleParser.sliceWithBoundary(longText, offsetChars = page1.nextOffset!!, maxChars = 75)
        assertFalse(page2.hasMore)
        assertTrue(page2.content.contains("Sentence three"))
    }

    @Test
    fun snippetExtractorUsesLeadWhenPreferredOrCreatesBodyWindow() {
        val lead = "Transistors are semiconductor devices used in modern electronics."
        val body = "Intro text. " + "Filler sentence about circuits. ".repeat(15) +
            "At Bell Labs in December 1947, Bardeen and Brattain demonstrated point-contact amplification."

        val exactSnippet = WikiSnippetExtractor.extract(lead, body, listOf("transistor"), preferLead = true)
        assertEquals(lead, exactSnippet)

        val bodySnippet = WikiSnippetExtractor.extract(lead, body, listOf("bell", "labs", "1947"), preferLead = false, maxChars = 140)
        assertTrue(bodySnippet.contains("Bell Labs"))
        assertTrue(bodySnippet.contains("1947"))
        assertTrue(bodySnippet.startsWith("…"))
    }

    @Test
    fun wikiDatabaseSupportsFts5SearchRedirectsStemmingAndArticleReading() = runTest {
        val dbFile = createSampleWikiDb()
        WikiDatabase(dbFile, JdbcSQLiteDriver()).use { db ->
            val info = db.inspect()
            assertEquals(1, info.schemaVersion)
            assertEquals(3L, info.articleCount)
            assertEquals(2L, info.redirectCount)

            // Exact title match ranks #1
            val exactHits = db.search("Transistor", limit = 5)
            assertTrue(exactHits.isNotEmpty())
            assertEquals("Transistor", exactHits.first().title)
            assertEquals("https://en.wikipedia.org/wiki/Transistor", exactHits.first().url)

            // Exact redirect match
            val redirectHits = db.search("BJT", limit = 5)
            assertTrue(redirectHits.isNotEmpty())
            assertEquals("Transistor", redirectHits.first().title)
            assertEquals("BJT", redirectHits.first().matchedRedirect)

            // Porter stemming + natural language stopword fallback
            val stemmedHits = db.search("who invented transistors at bell labs", limit = 5)
            assertTrue(stemmedHits.isNotEmpty())
            assertEquals("Transistor", stemmedHits.first().title)
            assertTrue(stemmedHits.first().snippet.contains("Bell Labs"))

            // Multi-word OR fallback when one term is absent
            val orHits = db.search("apollo moon xyznonexistent", limit = 5)
            assertTrue(orHits.isNotEmpty())
            assertEquals("Apollo 11", orHits.first().title)

            // Read article via redirect + section
            val redirectedPage = db.readArticle("BJT", section = "History")
            assertNotNull(redirectedPage)
            assertEquals("Transistor", redirectedPage!!.title)
            assertEquals("BJT", redirectedPage.resolvedFromRedirect)
            assertTrue(redirectedPage.sectionFound)
            assertTrue(redirectedPage.content.contains("Bell Labs"))

            // Fuzzy FTS title fallback (punctuation / Porter stemming)
            val fuzzyPage = db.readArticle("Apollo-11!")
            assertNotNull(fuzzyPage)
            assertEquals("Apollo 11", fuzzyPage!!.title)

            val stemmedTitlePage = db.readArticle("Transistors")
            assertNotNull(stemmedTitlePage)
            assertEquals("Transistor", stemmedTitlePage!!.title)

            // Missing section preserves available sections
            val missingSection = db.readArticle("Apollo 11", section = "Nonexistent")
            assertNotNull(missingSection)
            assertFalse(missingSection!!.sectionFound)
            assertEquals(listOf("Launch", "Lunar landing"), missingSection.sections)

            // Pagination
            val slice1 = db.readArticle("Transistor", offsetChars = 0, maxChars = 140)!!
            assertTrue(slice1.hasMore)
            assertNotNull(slice1.nextOffset)
            val slice2 = db.readArticle("Transistor", offsetChars = slice1.nextOffset!!, maxChars = 500)!!
            assertFalse(slice2.content.isEmpty())
        }
    }

    @Test
    fun wikiDatabaseInspectRejectsInvalidSchemaOrVersion() = runTest {
        val emptyDb = tempFolder.newFile("empty.db")
        DriverManager.getConnection("jdbc:sqlite:${emptyDb.absolutePath}").use { conn ->
            conn.createStatement().execute("CREATE TABLE other(x INT)")
        }
        WikiDatabase(emptyDb, JdbcSQLiteDriver()).use { db ->
            var threw = false
            try {
                db.inspect()
            } catch (_: IllegalStateException) {
                threw = true
            }
            assertTrue(threw)
        }

        val wrongVersionDb = createSampleWikiDb(schemaVersion = "99", name = "wrong-version.db")
        WikiDatabase(wrongVersionDb, JdbcSQLiteDriver()).use { db ->
            var threw = false
            try {
                db.inspect()
            } catch (_: IllegalStateException) {
                threw = true
            }
            assertTrue(threw)
        }
    }

    @Test
    fun extractWikipediaTitleFromUrlParsesValidUrlsAndRejectsOthers() {
        assertEquals("Transistor", extractWikipediaTitleFromUrl("https://en.wikipedia.org/wiki/Transistor"))
        assertEquals("Apollo 11", extractWikipediaTitleFromUrl("http://en.wikipedia.org/wiki/Apollo_11"))
        assertEquals("C++", extractWikipediaTitleFromUrl("https://en.wikipedia.org/wiki/C%2B%2B"))
        assertEquals(
            "Python (programming language)",
            extractWikipediaTitleFromUrl("https://en.wikipedia.org/wiki/Python_%28programming_language%29"),
        )
        assertEquals("Transistor", extractWikipediaTitleFromUrl("https://en.wikipedia.org/wiki/Transistor#History"))
        assertEquals(
            "Apollo 11",
            extractWikipediaTitleFromUrl("https://en.wikipedia.org/wiki/Apollo_11?oldid=12345#Launch"),
        )
        assertEquals("TCP/IP", extractWikipediaTitleFromUrl("https://en.wikipedia.org/wiki/TCP/IP"))

        assertNull(extractWikipediaTitleFromUrl("https://en.wikipedia.org/wiki/"))
        assertNull(extractWikipediaTitleFromUrl("https://en.wikipedia.org/wiki/#History"))
        assertNull(extractWikipediaTitleFromUrl("https://en.wikipedia.org/w/index.php?title=Transistor"))
        assertNull(extractWikipediaTitleFromUrl("https://fr.wikipedia.org/wiki/Transistor"))
        assertNull(extractWikipediaTitleFromUrl("https://example.com/wiki/Transistor"))
        assertNull(extractWikipediaTitleFromUrl("https://en.wikipedia.org/wiki/%ZZ"))
        assertNull(extractWikipediaTitleFromUrl("not a url"))
    }

    private fun createSampleWikiDb(
        schemaVersion: String = "1",
        name: String = "sample-wiki.db",
    ): File {
        val file = tempFolder.newFile(name)
        val transistorBody = """
            A transistor is a semiconductor device used to amplify or switch electrical signals.

            ## History
            John Bardeen, Walter Brattain, and William Shockley invented the point-contact transistor at Bell Labs in 1947.

            ## Types
            Modern electronics primarily rely on the MOSFET and bipolar junction transistor.
        """.trimIndent()
        val apolloBody = """
            Apollo 11 was the American spaceflight that first landed humans on the Moon.

            ## Launch
            Launched on July 16, 1969 aboard a Saturn V rocket from Kennedy Space Center.

            ## Lunar landing
            Neil Armstrong and Buzz Aldrin landed the lunar module Eagle on July 20, 1969.
        """.trimIndent()
        val siliconBody = """
            Silicon is a chemical element with symbol Si and atomic number 14.

            ## Semiconductors
            Ultra-pure silicon wafers form the substrate for integrated circuits and transistors.
        """.trimIndent()

        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { conn ->
            conn.createStatement().use { st ->
                st.execute("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
                st.execute(
                    """
                    CREATE TABLE articles (
                        id INTEGER PRIMARY KEY,
                        title TEXT NOT NULL,
                        normalized_title TEXT NOT NULL,
                        lead TEXT NOT NULL,
                        sections TEXT NOT NULL,
                        body_zlib BLOB NOT NULL,
                        word_count INTEGER NOT NULL,
                        popularity REAL NOT NULL DEFAULT 0.0
                    )
                    """.trimIndent(),
                )
                st.execute("CREATE UNIQUE INDEX idx_articles_norm_title ON articles(normalized_title)")
                st.execute(
                    """
                    CREATE TABLE redirects (
                        normalized_title TEXT PRIMARY KEY,
                        display_title TEXT NOT NULL,
                        article_id INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                st.execute("CREATE INDEX idx_redirects_article_id ON redirects(article_id)")
                st.execute(
                    """
                    CREATE VIRTUAL TABLE articles_fts USING fts5(
                        title,
                        aliases,
                        headings,
                        body,
                        content='',
                        detail=full,
                        tokenize='porter unicode61 remove_diacritics 2'
                    )
                    """.trimIndent(),
                )
            }

            fun insertArticle(
                id: Long,
                title: String,
                lead: String,
                sections: List<String>,
                body: String,
                popularity: Double,
                aliases: String,
            ) {
                conn.prepareStatement(
                    "INSERT INTO articles(id, title, normalized_title, lead, sections, body_zlib, word_count, popularity) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                ).use { ps ->
                    ps.setLong(1, id)
                    ps.setString(2, title)
                    ps.setString(3, normalizeWikiTitle(title))
                    ps.setString(4, lead)
                    ps.setString(5, JSONArray(sections).toString())
                    ps.setBytes(6, WikiCodec.compress(body))
                    ps.setInt(7, body.split(Regex("\\s+")).size)
                    ps.setDouble(8, popularity)
                    ps.executeUpdate()
                }
                conn.prepareStatement(
                    "INSERT INTO articles_fts(rowid, title, aliases, headings, body) VALUES (?, ?, ?, ?, ?)",
                ).use { ps ->
                    ps.setLong(1, id)
                    ps.setString(2, title)
                    ps.setString(3, aliases)
                    ps.setString(4, sections.joinToString(" "))
                    ps.setString(5, body)
                    ps.executeUpdate()
                }
            }

            insertArticle(
                id = 1L,
                title = "Transistor",
                lead = "A transistor is a semiconductor device used to amplify or switch electrical signals.",
                sections = listOf("History", "Types"),
                body = transistorBody,
                popularity = 0.95,
                aliases = "BJT Bipolar junction transistor",
            )
            insertArticle(
                id = 2L,
                title = "Apollo 11",
                lead = "Apollo 11 was the American spaceflight that first landed humans on the Moon.",
                sections = listOf("Launch", "Lunar landing"),
                body = apolloBody,
                popularity = 0.99,
                aliases = "First Moon landing",
            )
            insertArticle(
                id = 3L,
                title = "Silicon",
                lead = "Silicon is a chemical element with symbol Si and atomic number 14.",
                sections = listOf("Semiconductors"),
                body = siliconBody,
                popularity = 0.80,
                aliases = "",
            )

            conn.prepareStatement("INSERT INTO redirects(normalized_title, display_title, article_id) VALUES (?, ?, ?)").use { ps ->
                ps.setString(1, "bjt")
                ps.setString(2, "BJT")
                ps.setLong(3, 1L)
                ps.executeUpdate()

                ps.setString(1, "first moon landing")
                ps.setString(2, "First Moon landing")
                ps.setLong(3, 2L)
                ps.executeUpdate()
            }

            val meta = mapOf(
                "schema_version" to schemaVersion,
                "built_at" to "2026-11-30T00:00:00Z",
                "source_dump" to "sample.xml",
                "article_count" to "3",
                "redirect_count" to "2",
                "fts_detail" to "full",
            )
            conn.prepareStatement("INSERT INTO meta(key, value) VALUES (?, ?)").use { ps ->
                for ((k, v) in meta) {
                    ps.setString(1, k)
                    ps.setString(2, v)
                    ps.executeUpdate()
                }
            }
        }
        return file
    }
}
