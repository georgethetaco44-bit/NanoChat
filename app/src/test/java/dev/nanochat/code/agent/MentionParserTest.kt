package dev.nanochat.code.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MentionParserTest {

    @Test
    fun parseLeadingMentionNormalizesHandleAndExtractsPrompt() {
        assertEquals(
            ParsedMention(handle = "explore", remainingPrompt = "find all python files"),
            MentionParser.parseLeadingMention("@explore find all python files"),
        )
        assertEquals(
            ParsedMention(handle = "reviewer", remainingPrompt = "check auth.py for edge cases"),
            MentionParser.parseLeadingMention("  @Reviewer: check auth.py for edge cases"),
        )
        assertEquals(
            ParsedMention(handle = "sql_auditor", remainingPrompt = "line 1\nline 2"),
            MentionParser.parseLeadingMention("@SQL_Auditor - line 1\nline 2"),
        )
        assertEquals(
            ParsedMention(handle = "my-agent", remainingPrompt = "do work"),
            MentionParser.parseLeadingMention("@my-agent, do work"),
        )
        assertEquals(
            ParsedMention(handle = "explore", remainingPrompt = ""),
            MentionParser.parseLeadingMention("@explore"),
        )
    }

    @Test
    fun parseLeadingMentionIgnoresNonLeadingOrInvalidMentions() {
        assertNull(MentionParser.parseLeadingMention(""))
        assertNull(MentionParser.parseLeadingMention("   "))
        assertNull(MentionParser.parseLeadingMention("please ask @explore to check"))
        assertNull(MentionParser.parseLeadingMention("@"))
        assertNull(MentionParser.parseLeadingMention("@123 invalid"))
    }

    @Test
    fun extractMentionQueryAtCursorHandlesActiveAndInactivePositions() {
        assertEquals("ex", MentionParser.extractMentionQueryAtCursor("@ex"))
        assertEquals("rev", MentionParser.extractMentionQueryAtCursor("please check @rev"))
        assertEquals("my_agent", MentionParser.extractMentionQueryAtCursor("run @My_Agent"))
        assertEquals("cod", MentionParser.extractMentionQueryAtCursor("line1\n@cod"))
        assertEquals("", MentionParser.extractMentionQueryAtCursor("@"))
        assertEquals("", MentionParser.extractMentionQueryAtCursor("ask @"))

        assertNull(MentionParser.extractMentionQueryAtCursor(""))
        assertNull(MentionParser.extractMentionQueryAtCursor("hello world"))
        assertNull(MentionParser.extractMentionQueryAtCursor("@explore "))
        assertNull(MentionParser.extractMentionQueryAtCursor("contact user@example.com"))
    }
}
