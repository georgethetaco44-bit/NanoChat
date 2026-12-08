package dev.nanochat.data

import dev.nanochat.ai.ActionCard
import dev.nanochat.ai.ActionCardKind
import dev.nanochat.ai.PromptFormat
import dev.nanochat.ai.miniapp.MiniAppHtml
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SavedMiniAppStoreTest {
    @Test fun saveDeduplicatesByHtmlAndExistingIdAndSanitizesFields() {
        val tempDir = Files.createTempDirectory("mini-app-store-test").toFile()
        try {
            val file = File(tempDir, SavedMiniAppStore.FILE_NAME)
            val store = SavedMiniAppStore(file)
            assertTrue(store.apps.value.isEmpty())

            val html1 = "<!DOCTYPE html><html><body><input id=\"x\" type=\"range\"></body></html>"
            val first = store.save(
                title = "   Loan Calculator   ",
                html = "  $html1\n",
                sourceConversationId = 42L,
            )
            assertTrue(first.id.isNotBlank())
            assertEquals("Loan Calculator", first.title)
            assertEquals(html1, first.html)
            assertEquals(42L, first.sourceConversationId)
            assertEquals(first.createdAt, first.updatedAt)
            assertEquals(1, store.apps.value.size)

            Thread.sleep(5)
            // Saving the same normalized HTML updates existing record while preserving id & createdAt
            val dedupedByHtml = store.save(
                title = "   ",
                html = html1,
            )
            assertEquals(first.id, dedupedByHtml.id)
            assertEquals(first.createdAt, dedupedByHtml.createdAt)
            assertTrue(dedupedByHtml.updatedAt >= first.updatedAt)
            assertEquals("Mini App", dedupedByHtml.title)
            assertEquals(42L, dedupedByHtml.sourceConversationId)
            assertEquals(1, store.apps.value.size)

            Thread.sleep(5)
            val longTitle = "A".repeat(80)
            val oversizedHtml = "<!DOCTYPE html><html><body><div>" + "z".repeat(MiniAppHtml.MAX_HTML_CHARS + 500) + "</div></body></html>"
            val second = store.save(
                title = longTitle,
                html = oversizedHtml,
                existingId = "   ", // blank existingId should not force match
            )
            assertNotEquals(first.id, second.id)
            assertEquals(60, second.title.length)
            assertEquals(PromptFormat.clamp(oversizedHtml, MiniAppHtml.MAX_HTML_CHARS).first, second.html)
            assertTrue(second.html.length <= MiniAppHtml.MAX_HTML_CHARS)
            assertEquals(2, store.apps.value.size)

            Thread.sleep(5)
            // Updating by existingId allows changing HTML while keeping id and original createdAt
            val modifiedHtml = "<!DOCTYPE html><html><body><button>Go</button></body></html>"
            val updatedById = store.save(
                title = "Loan Calc v2",
                html = modifiedHtml,
                existingId = first.id,
            )
            assertEquals(first.id, updatedById.id)
            assertEquals(first.createdAt, updatedById.createdAt)
            assertEquals("Loan Calc v2", updatedById.title)
            assertEquals(modifiedHtml, updatedById.html)
            assertEquals(2, store.apps.value.size)
            assertEquals(first.id, store.apps.value.first().id)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test fun persistsAcrossInstancesSortedByUpdatedAtDescending() {
        val tempDir = Files.createTempDirectory("mini-app-store-persist").toFile()
        try {
            val file = File(tempDir, SavedMiniAppStore.FILE_NAME)
            val store1 = SavedMiniAppStore(file)
            val older = store1.save("Older App", "<html><body><button>1</button></body></html>", sourceConversationId = 7L)
            Thread.sleep(5)
            val newer = store1.save("Newer App", "<html><body><button>2</button></body></html>", sourceConversationId = 8L)

            val store2 = SavedMiniAppStore(file)
            val reloaded = store2.apps.value
            assertEquals(listOf(newer, older), reloaded)
            assertTrue(reloaded[0].updatedAt >= reloaded[1].updatedAt)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test fun renameDeleteFindByHtmlAndToActionCard() {
        val tempDir = Files.createTempDirectory("mini-app-store-ops").toFile()
        try {
            val file = File(tempDir, SavedMiniAppStore.FILE_NAME)
            val store = SavedMiniAppStore(file)
            val html = "<!DOCTYPE html><html><body><canvas id=\"c\"></canvas></body></html>"
            val saved = store.save("Canvas Sketch", html, sourceConversationId = 99L)

            assertNotNull(store.findByHtml("  $html\n"))
            assertNull(store.findByHtml("<html><body>other</body></html>"))

            // Blank rename is ignored
            store.rename(saved.id, "   ")
            assertEquals("Canvas Sketch", store.apps.value.single().title)

            Thread.sleep(5)
            store.rename(saved.id, "  ${"R".repeat(70)}  ")
            val renamed = store.apps.value.single()
            assertEquals("R".repeat(60), renamed.title)
            assertTrue(renamed.updatedAt >= saved.updatedAt)

            val card = store.toActionCard(renamed)
            assertEquals(
                ActionCard(
                    kind = ActionCardKind.MINI_APP,
                    title = renamed.title,
                    subtitle = "Saved mini-app · offline",
                    params = mapOf(
                        "html" to renamed.html,
                        "title" to renamed.title,
                        "saved_id" to renamed.id,
                    ),
                ),
                card,
            )

            // Persist rename & delete
            assertEquals(renamed, SavedMiniAppStore(file).apps.value.single())

            store.delete(renamed.id)
            assertTrue(store.apps.value.isEmpty())
            assertNull(store.findByHtml(html))
            assertTrue(SavedMiniAppStore(file).apps.value.isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test fun corruptOrInvalidJsonRecoversGracefully() {
        val tempDir = Files.createTempDirectory("mini-app-store-corrupt").toFile()
        try {
            val file = File(tempDir, SavedMiniAppStore.FILE_NAME)
            file.writeText("{not valid json", Charsets.UTF_8)
            val storeCorrupt = SavedMiniAppStore(file)
            assertTrue(storeCorrupt.apps.value.isEmpty())

            file.writeText("""["bad", 123, {"id": ""}, {"id": "no-html"}]""", Charsets.UTF_8)
            val storeBadEntries = SavedMiniAppStore(file)
            assertTrue(storeBadEntries.apps.value.isEmpty())

            // Can still save cleanly after corrupt recovery
            val saved = storeBadEntries.save("Recovered App", "<html><body><button>OK</button></body></html>")
            assertEquals(listOf(saved), SavedMiniAppStore(file).apps.value)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
