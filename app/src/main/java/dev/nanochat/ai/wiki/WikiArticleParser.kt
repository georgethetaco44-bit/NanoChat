package dev.nanochat.ai.wiki

import org.json.JSONArray
import java.util.Locale

/** Result of slicing article text around readable boundaries. */
data class TextSlice(
    val content: String,
    val totalChars: Int,
    val offsetChars: Int,
    val hasMore: Boolean,
    val nextOffset: Int?,
)

/** Result of extracting a section from an article body. */
data class ExtractedSection(
    val resolvedName: String,
    val text: String,
    val found: Boolean,
)

/** Parses Markdown section headings and cleanly slices offline Wikipedia article text. */
object WikiArticleParser {
    private val HEADING_LINE = Regex("^(#{2,6})\\s+(.+?)\\s*$")

    private data class HeadingEntry(
        val level: Int,
        val title: String,
        val lineStartOffset: Int,
    )

    fun parseSectionsJson(json: String): List<String> {
        if (json.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(json)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val item = arr.optString(i).trim()
                    if (item.isNotEmpty()) add(item)
                }
            }
        }.getOrDefault(emptyList())
    }

    fun extractSection(body: String, requestedSection: String?): ExtractedSection {
        val req = requestedSection?.trim().orEmpty()
        if (req.isEmpty()) {
            return ExtractedSection(resolvedName = "Full article", text = body, found = true)
        }

        val headings = findHeadings(body)
        val reqLower = req.lowercase(Locale.ROOT)
        if (reqLower in LEAD_ALIASES) {
            val leadEnd = headings.firstOrNull()?.lineStartOffset ?: body.length
            val leadText = body.substring(0, leadEnd).trim()
            return ExtractedSection(resolvedName = "Lead", text = leadText, found = true)
        }

        val match = headings.firstOrNull { it.title.equals(req, ignoreCase = true) }
            ?: headings.firstOrNull { it.title.lowercase(Locale.ROOT).startsWith(reqLower) }
            ?: headings.firstOrNull { it.title.lowercase(Locale.ROOT).contains(reqLower) }
            ?: return ExtractedSection(resolvedName = req, text = "", found = false)

        val matchIdx = headings.indexOf(match)
        val endOffset = headings.drop(matchIdx + 1)
            .firstOrNull { it.level <= match.level }
            ?.lineStartOffset
            ?: body.length

        val extracted = body.substring(match.lineStartOffset, endOffset).trim()
        return ExtractedSection(resolvedName = match.title, text = extracted, found = true)
    }

    fun sliceWithBoundary(text: String, offsetChars: Int, maxChars: Int): TextSlice {
        val total = text.length
        if (total == 0 || maxChars <= 0) {
            return TextSlice("", total, 0, hasMore = false, nextOffset = null)
        }
        val start = offsetChars.coerceIn(0, total)
        if (start >= total) {
            return TextSlice("", total, start, hasMore = false, nextOffset = null)
        }
        val rawEnd = minOf(total, start + maxChars)
        if (rawEnd >= total) {
            val slice = text.substring(start, total).trimEnd()
            return TextSlice(slice, total, start, hasMore = false, nextOffset = null)
        }

        val minAcceptableEnd = start + (maxChars * 3) / 4
        var end = rawEnd

        val paraBreak = text.lastIndexOf("\n\n", rawEnd)
        if (paraBreak >= minAcceptableEnd) {
            end = paraBreak
        } else {
            val lineBreak = text.lastIndexOf('\n', rawEnd)
            if (lineBreak >= minAcceptableEnd) {
                end = lineBreak
            } else {
                val sentenceEnd = findSentenceEnd(text, minAcceptableEnd, rawEnd)
                if (sentenceEnd != null) {
                    end = sentenceEnd
                }
            }
        }

        val slice = text.substring(start, end).trimEnd()
        var nextOffset = end
        while (nextOffset < total && text[nextOffset].isWhitespace()) {
            nextOffset++
        }
        val hasMore = nextOffset < total
        return TextSlice(
            content = slice,
            totalChars = total,
            offsetChars = start,
            hasMore = hasMore,
            nextOffset = if (hasMore) nextOffset else null,
        )
    }

    private fun findHeadings(body: String): List<HeadingEntry> {
        val out = mutableListOf<HeadingEntry>()
        var offset = 0
        for (line in body.lineSequence()) {
            val m = HEADING_LINE.matchEntire(line)
            if (m != null) {
                out += HeadingEntry(
                    level = m.groupValues[1].length,
                    title = m.groupValues[2].trim(),
                    lineStartOffset = offset,
                )
            }
            offset += line.length + 1
        }
        return out
    }

    private fun findSentenceEnd(text: String, minEnd: Int, maxEnd: Int): Int? {
        for (i in maxEnd - 1 downTo minEnd) {
            val ch = text[i]
            if ((ch == '.' || ch == '!' || ch == '?') &&
                (i + 1 >= text.length || text[i + 1].isWhitespace())
            ) {
                return i + 1
            }
        }
        return null
    }

    private val LEAD_ALIASES = setOf("lead", "intro", "introduction", "summary")
}
