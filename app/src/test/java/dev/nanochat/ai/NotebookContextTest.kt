package dev.nanochat.ai

import dev.nanochat.data.ProjectEntity
import dev.nanochat.data.ProjectSourceEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotebookContextTest {
    private fun source(
        id: Long,
        kind: String,
        title: String,
        text: String? = null,
        path: String? = null,
        sourceConversationId: Long? = null,
        enabled: Boolean = true,
        truncated: Boolean = false,
        updatedAt: Long = 1000L,
    ) = ProjectSourceEntity(
        id = id,
        projectId = 10L,
        kind = kind,
        title = title,
        text = text,
        path = path,
        sourceConversationId = sourceConversationId,
        enabled = enabled,
        truncated = truncated,
        createdAt = updatedAt,
        updatedAt = updatedAt,
    )

    @Test fun filterActiveSourcesExcludesDisabledAndCurrentConversationSummary() {
        val sources = listOf(
            source(1, ProjectSourceEntity.KIND_NOTE, "Enabled Note", text = "Keep me", enabled = true),
            source(2, ProjectSourceEntity.KIND_NOTE, "Disabled Note", text = "Drop me", enabled = false),
            source(
                3,
                ProjectSourceEntity.KIND_CHAT_SUMMARY,
                "Current Chat",
                text = "Self summary",
                sourceConversationId = 42L,
                enabled = true,
            ),
            source(
                4,
                ProjectSourceEntity.KIND_CHAT_SUMMARY,
                "Other Chat",
                text = "Peer summary",
                sourceConversationId = 99L,
                enabled = true,
            ),
        )

        val activeFor42 = NotebookContext.filterActiveSources(sources, currentConversationId = 42L)
        assertEquals(listOf(1L, 4L), activeFor42.map { it.id })

        // Unsaved conversation (<= 0L) does not exclude any enabled chat summary.
        val activeForNew = NotebookContext.filterActiveSources(sources, currentConversationId = 0L)
        assertEquals(listOf(1L, 3L, 4L), activeForNew.map { it.id })
    }

    @Test fun selectProjectImagesReturnsNewestEnabledNonBlankImagesUpToMaxSlots() {
        val sources = listOf(
            source(1, ProjectSourceEntity.KIND_IMAGE, "Old", path = "old.jpg", updatedAt = 100L),
            source(2, ProjectSourceEntity.KIND_IMAGE, "Disabled", path = "disabled.jpg", enabled = false, updatedAt = 900L),
            source(3, ProjectSourceEntity.KIND_IMAGE, "BlankPath", path = "   ", updatedAt = 800L),
            source(4, ProjectSourceEntity.KIND_DOCUMENT, "Doc", text = "not an image", updatedAt = 950L),
            source(5, ProjectSourceEntity.KIND_IMAGE, "NewestTieLowId", path = "tie1.jpg", updatedAt = 500L),
            source(6, ProjectSourceEntity.KIND_IMAGE, "NewestTieHighId", path = "tie2.jpg", updatedAt = 500L),
            source(7, ProjectSourceEntity.KIND_IMAGE, "Latest", path = "latest.jpg", updatedAt = 700L),
        )

        val top2 = NotebookContext.selectProjectImages(sources, currentConversationId = 1L, maxSlots = 2)
        assertEquals(listOf(7L, 6L), top2.map { it.id })

        assertTrue(NotebookContext.selectProjectImages(sources, currentConversationId = 1L, maxSlots = 0).isEmpty())
        assertTrue(NotebookContext.selectProjectImages(sources, currentConversationId = 1L, maxSlots = -3).isEmpty())
    }

    @Test fun buildNotebookSystemPromptUsesWaterFillingAndClampsInstructions() {
        val project = ProjectEntity(
            id = 10L,
            name = "Pixel Architecture",
            description = "Notes on on-device inference.",
            instructions = "I".repeat(NotebookContext.MAX_PROJECT_INSTRUCTIONS_CHARS + 300),
        )
        val shortNoteText = "Short critical fact: budget is 8k tokens."
        val otherSummaryText = "Previous chat decided to use Fast mode for summaries."
        val hugeDocBody = (1..2000).joinToString("\n") { "Line $it of huge specification document." }
        val preTruncatedNote = "Pre-truncated extract"

        val sources = listOf(
            source(1, ProjectSourceEntity.KIND_NOTE, "Quick Note", text = shortNoteText),
            source(
                2,
                ProjectSourceEntity.KIND_CHAT_SUMMARY,
                "Self Chat",
                text = "Must never appear",
                sourceConversationId = 7L,
            ),
            source(
                3,
                ProjectSourceEntity.KIND_CHAT_SUMMARY,
                "Design Chat",
                text = otherSummaryText,
                sourceConversationId = 8L,
            ),
            source(4, ProjectSourceEntity.KIND_DOCUMENT, "Spec", text = hugeDocBody),
            source(
                5,
                ProjectSourceEntity.KIND_NOTE,
                "Imported Extract",
                text = preTruncatedNote,
                truncated = true,
            ),
        )

        val prompt = NotebookContext.buildNotebookSystemPrompt(
            baseSystemPrompt = "Be concise.",
            project = project,
            sources = sources,
            currentConversationId = 7L,
            mode = NanoMode.FAST,
        )

        assertTrue(prompt.startsWith("Be concise."))
        assertTrue(prompt.contains("You are working inside the notebook project \"Pixel Architecture\"."))
        assertTrue(prompt.contains("Notes on on-device inference."))
        assertTrue(prompt.contains("Project instructions (truncated):"))
        assertFalse(prompt.contains("I".repeat(NotebookContext.MAX_PROJECT_INSTRUCTIONS_CHARS + 50)))

        // Short note and peer chat summary keep their full text without truncation.
        assertTrue(prompt.contains("[Note] \"Quick Note\":\n$shortNoteText"))
        assertTrue(prompt.contains("[Chat summary] \"Design Chat\":\n$otherSummaryText"))

        // Self chat summary is excluded.
        assertFalse(prompt.contains("Must never appear"))

        // Huge doc is marked truncated, and pre-truncated source keeps its (truncated) marker.
        assertTrue(prompt.contains("[Document] \"Spec\" (truncated):"))
        assertTrue(prompt.contains("[Note] \"Imported Extract\" (truncated):\n$preTruncatedNote"))
        assertTrue(prompt.length < hugeDocBody.length)

        // Grounding note is present and sections use markdown ## headers.
        assertTrue(prompt.contains("Rely on the active notebook sources"))
        assertTrue(prompt.contains("## Notebook Project"))
        assertTrue(prompt.contains("## Project instructions (truncated):"))
        assertTrue(prompt.contains("## Active Notebook Sources"))
        assertTrue(prompt.contains("## Instructions"))
    }

    @Test fun buildNotebookSystemPromptUsesSemanticExcerptsWhenProvided() {
        val project = ProjectEntity(id = 11L, name = "Research Notes")
        val hugeDocBody = "Intro filler.\n" + (1..1500).joinToString("\n") { "Irrelevant line $it." }
        val sources = listOf(
            source(1, ProjectSourceEntity.KIND_DOCUMENT, "Handbook", text = hugeDocBody),
        )
        val prompt = NotebookContext.buildNotebookSystemPrompt(
            baseSystemPrompt = null,
            project = project,
            sources = sources,
            currentConversationId = 1L,
            mode = NanoMode.FAST,
            semanticExcerpts = mapOf(1L to "Section 9: Use prefix caching for text-only FULL sessions."),
        )

        assertTrue(prompt.contains("[Document] \"Handbook\" (excerpts):"))
        assertTrue(prompt.contains("Section 9: Use prefix caching for text-only FULL sessions."))
    }
}
