package dev.nanochat.ai.embeddings

import dev.nanochat.data.AttachmentEntity
import dev.nanochat.data.MessageEntity
import dev.nanochat.data.MessageWithAttachments
import dev.nanochat.data.ProjectSourceEntity
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SemanticRetrieverTest {
    /**
     * Deterministic 4D keyword embedder for unit tests:
     * - dim 0: quantum / physics / mars / orbit
     * - dim 1: sourdough / baking / yeast / flour
     * - dim 2: tax / deduction / invoice / fiscal
     * - dim 3: kotlin / room / database / migration
     */
    private class FakeTextEmbedder(
        var ready: Boolean = true,
        var failQueries: Boolean = false,
        var failDocs: Boolean = false,
    ) : TextEmbedder {
        val queryCalls = AtomicInteger(0)
        val docCalls = AtomicInteger(0)

        override suspend fun isReady(): Boolean = ready
        override suspend fun modelSignature(): String? = if (ready) "fake_gemma_v2" else null
        override suspend fun dimension(): Int? = if (ready) 4 else null

        override suspend fun embedDocument(text: String, title: String?): FloatArray? {
            if (!ready || failDocs) return null
            docCalls.incrementAndGet()
            return vectorFor(if (title.isNullOrBlank()) text else "$title\n$text")
        }

        override suspend fun embedQuery(text: String): FloatArray? {
            if (!ready || failQueries) return null
            queryCalls.incrementAndGet()
            return vectorFor(text)
        }

        override suspend fun embedSimilarity(text: String): FloatArray? =
            if (!ready) null else vectorFor(text)

        override fun close() = Unit

        private fun vectorFor(text: String): FloatArray {
            val lower = text.lowercase()
            val v = FloatArray(4)
            if (listOf("quantum", "entanglement", "qubit", "mars", "orbit", "orbital").any { it in lower }) v[0] += 1f
            if (listOf("sourdough", "baking", "yeast", "flour", "bread", "starter").any { it in lower }) v[1] += 1f
            if (listOf("tax", "deduction", "invoice", "fiscal", "ledger").any { it in lower }) v[2] += 1f
            if (listOf("kotlin", "room", "database", "migration", "sqlite").any { it in lower }) v[3] += 1f
            if (v.all { it == 0f }) return floatArrayOf(0f, 0f, 0f, 0f)
            return v
        }
    }

    private fun source(
        id: Long,
        title: String,
        text: String?,
        kind: String = ProjectSourceEntity.KIND_DOCUMENT,
        enabled: Boolean = true,
    ) = ProjectSourceEntity(
        id = id,
        projectId = 1L,
        kind = kind,
        title = title,
        text = text,
        enabled = enabled,
    )

    private fun message(
        id: Long,
        text: String,
        status: String = MessageEntity.STATUS_DONE,
        attachments: List<AttachmentEntity> = emptyList(),
        createdAt: Long = id * 1000L,
    ) = MessageWithAttachments(
        message = MessageEntity(
            id = id,
            conversationId = 1L,
            role = MessageEntity.ROLE_USER,
            text = text,
            status = status,
            createdAt = createdAt,
        ),
        attachments = attachments,
    )

    @Test fun chunkTextHandlesBlankShortBoundariesAndNoDuplicateTail() {
        assertTrue(SemanticRetriever.chunkText("").isEmpty())
        assertTrue(SemanticRetriever.chunkText("   \n\t  ").isEmpty())
        assertTrue(SemanticRetriever.chunkText("hello", maxChars = 0).isEmpty())

        assertEquals(listOf("hello world"), SemanticRetriever.chunkText("  hello world  ", maxChars = 50))

        val p1 = "First paragraph explaining architecture basics. " + "alpha ".repeat(20).trim()
        val p2 = "Second paragraph covering orbital mechanics. " + "beta ".repeat(20).trim()
        val p3 = "Third paragraph summarizing test coverage. " + "gamma ".repeat(20).trim()
        val doc = "$p1\n\n$p2\n\n$p3"

        val chunks = SemanticRetriever.chunkText(doc, maxChars = 220, overlapChars = 40)
        assertTrue(chunks.size >= 3)
        assertTrue(chunks.all { it.isNotEmpty() && it.length <= 220 })
        // Distinct chunks without identical consecutive fragments, and end of text preserved.
        for (i in 1 until chunks.size) {
            assertFalse(chunks[i] == chunks[i - 1])
        }
        assertTrue(chunks.first().startsWith("First paragraph"))
        assertTrue(chunks.last().endsWith("gamma"))
    }

    @Test fun chunkTextTerminatesOnUnbrokenTextExtremeOverlapAndSurrogates() {
        val unbroken = "x".repeat(900)
        val chunks = SemanticRetriever.chunkText(unbroken, maxChars = 100, overlapChars = 500)
        assertTrue(chunks.isNotEmpty())
        assertTrue(chunks.all { it.length <= 100 })
        assertTrue(chunks.last().endsWith("x"))

        val negOverlap = SemanticRetriever.chunkText("word ".repeat(60), maxChars = 80, overlapChars = -20)
        assertTrue(negOverlap.isNotEmpty())
        assertTrue(negOverlap.all { it.length <= 80 })

        // Ensure surrogate pairs aren't split mid-codepoint.
        val emojis = "\uD83D\uDE80".repeat(30) // 60 UTF-16 chars, 30 codepoints
        val emojiChunks = SemanticRetriever.chunkText(emojis, maxChars = 15, overlapChars = 4)
        assertTrue(emojiChunks.isNotEmpty())
        for (c in emojiChunks) {
            assertTrue(c.length <= 15)
            assertFalse(Character.isHighSurrogate(c.last()))
            assertFalse(Character.isLowSurrogate(c.first()))
        }
    }

    @Test fun cosineSimilarityHandlesStandardAndDegenerateVectors() {
        assertEquals(1f, SemanticRetriever.cosineSimilarity(floatArrayOf(1f, 2f, 3f), floatArrayOf(2f, 4f, 6f)), 1e-5f)
        assertEquals(-1f, SemanticRetriever.cosineSimilarity(floatArrayOf(1f, -2f), floatArrayOf(-3f, 6f)), 1e-5f)
        assertEquals(0f, SemanticRetriever.cosineSimilarity(floatArrayOf(1f, 0f), floatArrayOf(0f, 1f)), 1e-5f)

        assertEquals(0f, SemanticRetriever.cosineSimilarity(floatArrayOf(), floatArrayOf()), 1e-6f)
        assertEquals(0f, SemanticRetriever.cosineSimilarity(floatArrayOf(1f, 2f), floatArrayOf(1f)), 1e-6f)
        assertEquals(0f, SemanticRetriever.cosineSimilarity(floatArrayOf(0f, 0f), floatArrayOf(1f, 2f)), 1e-6f)
        assertEquals(0f, SemanticRetriever.cosineSimilarity(floatArrayOf(Float.NaN, 1f), floatArrayOf(1f, 1f)), 1e-6f)
        assertEquals(0f, SemanticRetriever.cosineSimilarity(floatArrayOf(Float.POSITIVE_INFINITY, 1f), floatArrayOf(1f, 1f)), 1e-6f)
    }

    @Test fun selectNotebookSourceExcerptsReturnsNullWhenUnderBudgetBlankOrNotReady() = runTest {
        val embedder = FakeTextEmbedder(ready = true)
        val shortSources = listOf(
            source(1L, "Note", "Short note about quantum physics."),
        )

        // Under budget -> fast null fallback without touching embedder.
        assertNull(
            SemanticRetriever.selectNotebookSourceExcerpts(
                sources = shortSources,
                query = "quantum",
                totalCharBudget = 500,
                embedder = embedder,
            ),
        )
        assertEquals(0, embedder.queryCalls.get())

        // Blank query -> null.
        assertNull(
            SemanticRetriever.selectNotebookSourceExcerpts(
                sources = listOf(source(1L, "Big", "x".repeat(600))),
                query = "   ",
                totalCharBudget = 100,
                embedder = embedder,
            ),
        )

        // Embedder not ready -> null.
        embedder.ready = false
        assertNull(
            SemanticRetriever.selectNotebookSourceExcerpts(
                sources = listOf(source(1L, "Big", "quantum ".repeat(100))),
                query = "quantum",
                totalCharBudget = 200,
                embedder = embedder,
            ),
        )

        // Images / disabled sources only -> null.
        embedder.ready = true
        assertNull(
            SemanticRetriever.selectNotebookSourceExcerpts(
                sources = listOf(
                    source(1L, "Img", "quantum ".repeat(100), kind = ProjectSourceEntity.KIND_IMAGE),
                    source(2L, "Off", "quantum ".repeat(100), enabled = false),
                ),
                query = "quantum",
                totalCharBudget = 100,
                embedder = embedder,
            ),
        )
    }

    @Test fun selectNotebookSourceExcerptsPicksRelevantChunksAndCachesVectors() = runTest {
        val tempDir = Files.createTempDirectory("sem-notebook-test").toFile()
        try {
            val index = EmbeddingIndexStore(File(tempDir, "idx.bin"))
            val embedder = FakeTextEmbedder()

            val shortNote = source(1L, "Quick Note", "Meeting at 3pm.", kind = ProjectSourceEntity.KIND_NOTE)
            val noiseA = "Sourdough starter relies on wild yeast and flour fermentation. " + "baking ".repeat(70)
            val noiseB = "Quarterly tax deductions require every itemized invoice in the ledger. " + "fiscal ".repeat(70)
            val targetSection = "Quantum entanglement links qubit states across arbitrary orbital distances around Mars. " +
                "quantum entanglement measurement preserves correlation."
            val noiseC = "Additional sourdough hydration notes with flour ratios and yeast schedules. " + "bread ".repeat(70)

            val hugeDoc = source(
                id = 2L,
                title = "Collected Notes",
                text = listOf(noiseA, noiseB, targetSection, noiseC).joinToString("\n\n"),
            )

            val budget = 600
            val result = SemanticRetriever.selectNotebookSourceExcerpts(
                sources = listOf(shortNote, hugeDoc),
                query = "How does quantum entanglement work?",
                totalCharBudget = budget,
                embedder = embedder,
                index = index,
            )

            assertNotNull(result)
            assertEquals("Meeting at 3pm.", result!![1L])
            val docExcerpt = result[2L]
            assertNotNull(docExcerpt)
            assertTrue(docExcerpt!!.contains("Quantum entanglement links qubit states"))
            assertFalse(docExcerpt.contains("Sourdough starter relies on wild yeast"))
            assertFalse(docExcerpt.contains("Quarterly tax deductions"))
            assertTrue(result.values.sumOf { it.length } <= budget)

            val callsAfterFirstRun = embedder.docCalls.get()
            assertTrue(callsAfterFirstRun > 0)
            assertTrue(index.size() > 0)

            // Second run with persisted index should hit cache and not re-embed document chunks.
            val reloadedIndex = EmbeddingIndexStore(File(tempDir, "idx.bin"))
            val secondResult = SemanticRetriever.selectNotebookSourceExcerpts(
                sources = listOf(shortNote, hugeDoc),
                query = "quantum entanglement",
                totalCharBudget = budget,
                embedder = embedder,
                index = reloadedIndex,
            )
            assertNotNull(secondResult)
            assertEquals(callsAfterFirstRun, embedder.docCalls.get())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test fun selectNotebookSourceExcerptsHandlesTightBudgetAndCapsChunksOnMassiveDoc() = runTest {
        val embedder = FakeTextEmbedder()
        val sections = (0 until 65).map { idx ->
            if (idx == 64) {
                "Section $idx: Quantum qubit teleportation protocol reaches orbital relay."
            } else {
                "Section $idx: Sourdough flour and yeast starter notes number $idx. " + "baking ".repeat(40)
            }
        }
        val massiveDoc = source(10L, "Massive Manual", sections.joinToString("\n\n"))

        // Massive doc with >32 chunks is capped at <= 32 chunk embeddings per source.
        val normal = SemanticRetriever.selectNotebookSourceExcerpts(
            sources = listOf(massiveDoc),
            query = "quantum qubit teleportation",
            totalCharBudget = 850,
            embedder = embedder,
        )
        assertNotNull(normal)
        assertTrue(normal!![10L]!!.length <= 850)
        assertTrue(embedder.docCalls.get() <= 32)
        assertTrue(normal[10L]!!.contains("Quantum qubit teleportation"))

        // Very tight budget smaller than a single chunk still isolates the relevant sub-window within budget.
        val tightEmbedder = FakeTextEmbedder()
        val tight = SemanticRetriever.selectNotebookSourceExcerpts(
            sources = listOf(massiveDoc),
            query = "quantum qubit teleportation",
            totalCharBudget = 160,
            embedder = tightEmbedder,
        )
        assertNotNull(tight)
        assertTrue(tight!![10L]!!.length <= 160)
        assertTrue(tightEmbedder.docCalls.get() <= 48)
        assertTrue(tight[10L]!!.contains("Quantum qubit teleportation"))
    }

    @Test fun hybridRankMessageIdsPreservesLexicalOrderAndAppendsSortedSemanticMatches() = runTest {
        val tempDir = Files.createTempDirectory("sem-msg-test").toFile()
        try {
            val index = EmbeddingIndexStore(File(tempDir, "msg_idx.bin"))
            val embedder = FakeTextEmbedder()

            val messages = listOf(
                message(1L, "Tell me about sourdough bread baking"),
                message(2L, "Exact lexical hit for database"),
                message(3L, "Kotlin Room migration checklist for SQLite schema", createdAt = 3000L),
                message(4L, "Broken error reply mentioning Kotlin Room migration", status = MessageEntity.STATUS_ERROR),
                message(5L, "Second lexical hit"),
                message(6L, "   "),
                message(
                    id = 7L,
                    text = "See attached notes",
                    attachments = listOf(
                        AttachmentEntity(
                            kind = AttachmentEntity.KIND_DOCUMENT,
                            name = "db_notes.md",
                            text = "Room migration step",
                        ),
                    ),
                    createdAt = 7000L,
                ),
                message(8L, "Completely unrelated tax invoice ledger"),
            )

            // Query too short -> lexicalIds unchanged.
            assertEquals(
                listOf(5L, 2L),
                SemanticRetriever.hybridRankMessageIds(messages, "db", listOf(5L, 2L), embedder),
            )

            // Not ready -> lexicalIds unchanged.
            embedder.ready = false
            assertEquals(
                listOf(5L, 2L),
                SemanticRetriever.hybridRankMessageIds(messages, "sqlite schema", listOf(5L, 2L), embedder),
            )
            embedder.ready = true

            // Lexical IDs stay first in given order (5L, 2L), followed by semantic matches (7L, 3L) sorted by score/recency,
            // excluding error (4L), blank (6L), already-lexical (2L, 5L), and below-threshold (1L, 8L).
            val ranked = SemanticRetriever.hybridRankMessageIds(
                messages = messages,
                query = "kotlin room sqlite migration",
                lexicalIds = listOf(5L, 2L),
                embedder = embedder,
                index = index,
                minScore = 0.42f,
                maxSemanticAdds = 12,
            )
            assertEquals(listOf(5L, 2L, 7L, 3L), ranked)

            // Verify maxSemanticAdds cap works.
            val capped = SemanticRetriever.hybridRankMessageIds(
                messages = messages,
                query = "kotlin room sqlite migration",
                lexicalIds = listOf(5L, 2L),
                embedder = embedder,
                index = index,
                minScore = 0.42f,
                maxSemanticAdds = 1,
            )
            assertEquals(listOf(5L, 2L, 7L), capped)

            // Second run with persisted cache uses cached doc vectors without extra embedDocument calls.
            val docCallsBeforeReload = embedder.docCalls.get()
            val reloaded = EmbeddingIndexStore(File(tempDir, "msg_idx.bin"))
            val cachedRanked = SemanticRetriever.hybridRankMessageIds(
                messages = messages,
                query = "kotlin room sqlite migration",
                lexicalIds = listOf(5L, 2L),
                embedder = embedder,
                index = reloaded,
            )
            assertEquals(listOf(5L, 2L, 7L, 3L), cachedRanked)
            assertEquals(docCallsBeforeReload, embedder.docCalls.get())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test fun hybridRankMessageIdsCapsCandidateWindowToMostRecent150() = runTest {
        val embedder = FakeTextEmbedder()
        val oldRelevant = message(1L, "Quantum entanglement in ancient ledger")
        val recentNoise = (2L..165L).map { id ->
            message(id, "Sourdough bread recipe variation $id")
        }
        val all = listOf(oldRelevant) + recentNoise

        val ranked = SemanticRetriever.hybridRankMessageIds(
            messages = all,
            query = "quantum entanglement",
            lexicalIds = emptyList(),
            embedder = embedder,
        )
        // Old message #1 is outside the most recent 150 usable messages window.
        assertTrue(ranked.isEmpty())
        assertEquals(150, embedder.docCalls.get())
    }
}
