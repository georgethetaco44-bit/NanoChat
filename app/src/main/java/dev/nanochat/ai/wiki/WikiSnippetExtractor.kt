package dev.nanochat.ai.wiki

import java.util.Locale

/** Builds concise, readable search snippets from article leads or keyword-matched body windows. */
object WikiSnippetExtractor {
    private val WHITESPACE = Regex("\\s+")

    fun extract(
        lead: String,
        body: String,
        keywords: List<String>,
        preferLead: Boolean,
        maxChars: Int = 380,
    ): String {
        val cleanLead = normalizeWhitespace(lead)
        val cleanBody = normalizeWhitespace(body)
        if (cleanLead.isEmpty() && cleanBody.isEmpty()) return ""

        val lowerLead = cleanLead.lowercase(Locale.ROOT)
        val allInLead = keywords.isNotEmpty() && keywords.all { lowerLead.contains(it) }
        if (preferLead || keywords.isEmpty() || allInLead || cleanBody.isEmpty()) {
            val source = cleanLead.ifEmpty { cleanBody }
            return trimFromStart(source, maxChars)
        }

        val lowerBody = cleanBody.lowercase(Locale.ROOT)
        val bestIndex = findBestWindowOffset(lowerBody, keywords, maxChars)
        if (bestIndex < 0) {
            return trimFromStart(cleanLead.ifEmpty { cleanBody }, maxChars)
        }

        val windowStartRaw = (bestIndex - maxChars / 4).coerceAtLeast(0)
        val windowStart = snapStartToWord(cleanBody, windowStartRaw)
        val windowEndRaw = minOf(cleanBody.length, windowStart + maxChars)
        val windowEnd = if (windowEndRaw >= cleanBody.length) {
            cleanBody.length
        } else {
            snapEndToWord(cleanBody, windowStart, windowEndRaw)
        }

        val piece = cleanBody.substring(windowStart, windowEnd).trim()
        return buildString {
            if (windowStart > 0) append('…')
            append(piece)
            if (windowEnd < cleanBody.length) append('…')
        }
    }

    private fun findBestWindowOffset(lowerBody: String, keywords: List<String>, windowChars: Int): Int {
        val hits = mutableListOf<Pair<Int, String>>()
        for (kw in keywords) {
            if (kw.isEmpty()) continue
            var idx = lowerBody.indexOf(kw)
            var count = 0
            while (idx >= 0 && count < 12) {
                hits += idx to kw
                count++
                idx = lowerBody.indexOf(kw, idx + kw.length)
            }
        }
        if (hits.isEmpty()) return -1
        hits.sortBy { it.first }

        var bestOffset = hits.first().first
        var bestDistinct = 0
        var bestTotal = 0

        for (i in hits.indices) {
            val start = hits[i].first
            val limit = start + windowChars
            val distinct = HashSet<String>()
            var total = 0
            for (j in i until hits.size) {
                if (hits[j].first > limit) break
                distinct += hits[j].second
                total++
            }
            if (distinct.size > bestDistinct || (distinct.size == bestDistinct && total > bestTotal)) {
                bestDistinct = distinct.size
                bestTotal = total
                bestOffset = start
            }
        }
        return bestOffset
    }

    private fun trimFromStart(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        val end = snapEndToWord(text, 0, maxChars - 1)
        return text.substring(0, end).trimEnd() + "…"
    }

    private fun snapStartToWord(text: String, rawStart: Int): Int {
        if (rawStart <= 0) return 0
        val space = text.indexOf(' ', rawStart)
        return if (space in rawStart until (rawStart + 32).coerceAtMost(text.length)) {
            space + 1
        } else {
            rawStart
        }
    }

    private fun snapEndToWord(text: String, minStart: Int, rawEnd: Int): Int {
        if (rawEnd >= text.length) return text.length
        val minAcceptable = minStart + ((rawEnd - minStart) * 2) / 3
        val space = text.lastIndexOf(' ', rawEnd)
        return if (space >= minAcceptable) space else rawEnd
    }

    private fun normalizeWhitespace(text: String): String =
        text.trim().replace(WHITESPACE, " ")
}
