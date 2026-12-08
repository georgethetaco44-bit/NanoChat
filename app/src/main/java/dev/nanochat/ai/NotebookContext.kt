package dev.nanochat.ai

import dev.nanochat.data.ProjectEntity
import dev.nanochat.data.ProjectSourceEntity

/**
 * Pure Kotlin helpers for grounding prompts inside a Gemini Notebook project.
 * Contains no Android dependencies so JVM unit tests can run directly.
 */
object NotebookContext {
    const val MAX_PROJECT_INSTRUCTIONS_CHARS = 1500
    private const val MAX_PROJECT_DESCRIPTION_CHARS = 300
    private const val MIN_SOURCE_FLOOR_CHARS = 250

    fun sourceCharBudget(historyCap: Int): Int =
        (historyCap * 0.40 * PromptFormat.CHARS_PER_TOKEN).toInt()

    /**
     * Keeps only enabled sources and excludes the current conversation's own chat summary
     * to prevent self-referential feedback loops.
     */
    fun filterActiveSources(
        sources: List<ProjectSourceEntity>,
        currentConversationId: Long,
    ): List<ProjectSourceEntity> = sources.filter {
        it.enabled && !(it.isChatSummary && currentConversationId > 0L && it.sourceConversationId == currentConversationId)
    }

    /**
     * Selects up to [maxSlots] newest active image sources with non-blank paths.
     */
    fun selectProjectImages(
        sources: List<ProjectSourceEntity>,
        currentConversationId: Long,
        maxSlots: Int,
    ): List<ProjectSourceEntity> {
        val limit = maxSlots.coerceAtLeast(0)
        if (limit == 0) return emptyList()
        return filterActiveSources(sources, currentConversationId)
            .filter { it.isImage && !it.path.isNullOrBlank() }
            .sortedWith(
                compareByDescending<ProjectSourceEntity> { it.updatedAt }
                    .thenByDescending { it.id },
            )
            .take(limit)
    }

    fun buildNotebookSystemPrompt(
        baseSystemPrompt: String?,
        project: ProjectEntity,
        sources: List<ProjectSourceEntity>,
        currentConversationId: Long,
        mode: NanoMode,
        semanticExcerpts: Map<Long, String> = emptyMap(),
    ): String {
        val sections = mutableListOf<String>()

        baseSystemPrompt?.trim()?.takeIf { it.isNotEmpty() }?.let {
            sections += it
        }

        val header = buildString {
            append("## Notebook Project\n")
            append("You are working inside the notebook project \"")
            append(project.name.trim())
            append("\".")
            val desc = project.description.trim()
            if (desc.isNotEmpty()) {
                val (clampedDesc, _) = PromptFormat.clamp(desc, MAX_PROJECT_DESCRIPTION_CHARS)
                append('\n')
                append(clampedDesc)
            }
        }
        sections += header

        val instructions = project.instructions.trim()
        if (instructions.isNotEmpty()) {
            val (clampedInstructions, cut) = PromptFormat.clamp(instructions, MAX_PROJECT_INSTRUCTIONS_CHARS)
            val suffix = if (cut) " (truncated)" else ""
            sections += "## Project instructions$suffix:\n$clampedInstructions"
        }

        val textSources = filterActiveSources(sources, currentConversationId)
            .filter { !it.isImage && !it.text.isNullOrBlank() }

        if (textSources.isNotEmpty()) {
            val allocations = allocateSourceBudgets(
                lengths = textSources.map { src ->
                    (semanticExcerpts[src.id] ?: src.text.orEmpty()).trim().length
                },
                totalBudget = sourceCharBudget(mode.historyCap),
            )
            val blocks = textSources.mapIndexedNotNull { idx, source ->
                val alloc = allocations[idx]
                if (alloc <= 0) return@mapIndexedNotNull null
                val tag = when (source.kind) {
                    ProjectSourceEntity.KIND_NOTE -> "[Note]"
                    ProjectSourceEntity.KIND_CHAT_SUMMARY -> "[Chat summary]"
                    ProjectSourceEntity.KIND_DOCUMENT -> "[Document]"
                    else -> "[Source]"
                }
                val rawBody = source.text.orEmpty().trim()
                val customExcerpt = semanticExcerpts[source.id]?.trim()?.takeIf { it.isNotEmpty() }
                val sourceBody = customExcerpt ?: rawBody
                val (body, cut) = PromptFormat.clamp(sourceBody, alloc)
                val isSemanticExcerpt = customExcerpt != null && customExcerpt.length < rawBody.length
                val truncatedNote = when {
                    isSemanticExcerpt -> " (excerpts)"
                    cut || source.truncated -> " (truncated)"
                    else -> ""
                }
                "$tag \"${source.title}\"$truncatedNote:\n$body"
            }
            if (blocks.isNotEmpty()) {
                sections += "## Active Notebook Sources\n\n" + blocks.joinToString("\n\n")
            }
        }

        sections += "## Instructions\nRely on the active notebook sources when answering. " +
            "If a detail is absent from those sources, say so clearly and distinguish facts from your own knowledge."

        return sections.joinToString("\n\n")
    }

    /**
     * Water-filling fair-share allocation: sorts items by length ascending so short notes and
     * chat summaries preserve their full content while large documents absorb remaining budget.
     */
    private fun allocateSourceBudgets(lengths: List<Int>, totalBudget: Int): IntArray {
        val result = IntArray(lengths.size)
        if (lengths.isEmpty() || totalBudget <= 0) return result

        val floor = if (totalBudget >= lengths.size * MIN_SOURCE_FLOOR_CHARS) MIN_SOURCE_FLOOR_CHARS else 0
        val sorted = lengths.withIndex().sortedBy { it.value }
        var remainingBudget = totalBudget
        var remainingCount = sorted.size

        for ((origIdx, len) in sorted) {
            if (remainingBudget <= 0) {
                result[origIdx] = 0
                remainingCount--
                continue
            }
            val fairShare = maxOf(floor, remainingBudget / remainingCount).coerceAtMost(remainingBudget)
            val alloc = minOf(len, fairShare)
            result[origIdx] = alloc
            remainingBudget -= alloc
            remainingCount--
        }
        return result
    }
}
