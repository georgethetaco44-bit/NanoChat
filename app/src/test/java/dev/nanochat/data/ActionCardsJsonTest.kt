package dev.nanochat.data

import dev.nanochat.ai.ActionCard
import dev.nanochat.ai.ActionCardKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionCardsJsonTest {
    @Test fun encodeEmptyReturnsNull() {
        assertNull(ActionCardsJson.encode(emptyList()))
    }

    @Test fun roundTripAllKindsWithParamsAndSubtitles() {
        val cards = listOf(
            ActionCard(
                kind = ActionCardKind.ALARM,
                title = "Alarm · 07:30",
                subtitle = "Morning run",
                params = mapOf("hour" to "7", "minute" to "30", "label" to "Morning run"),
            ),
            ActionCard(
                kind = ActionCardKind.TIMER,
                title = "Timer · 5m",
                subtitle = "Tea",
                params = mapOf("seconds" to "300", "label" to "Tea"),
            ),
            ActionCard(
                kind = ActionCardKind.CALENDAR_EVENT,
                title = "Design sync",
                subtitle = "2026-11-20T14:00 · Room 4B",
                params = mapOf(
                    "title" to "Design sync",
                    "start_iso" to "2026-11-20T14:00:00Z",
                    "end_iso" to "2026-11-20T15:00:00Z",
                    "location" to "Room 4B",
                    "description" to "Review Q4 roadmap",
                ),
            ),
            ActionCard(
                kind = ActionCardKind.EMAIL,
                title = "Project update",
                subtitle = "To: team@example.com",
                params = mapOf("to" to "team@example.com", "subject" to "Project update", "body" to "Line 1\nLine 2"),
            ),
            ActionCard(
                kind = ActionCardKind.SMS,
                title = "Text to +15551234567",
                subtitle = "",
                params = emptyMap(),
            ),
            ActionCard(
                kind = ActionCardKind.CODE_RUN,
                title = "Python · 42 ms",
                subtitle = "76127",
                params = mapOf(
                    "code" to "sum(range(10))",
                    "output" to "Result: 45",
                    "ok" to "true",
                    "duration_ms" to "42",
                ),
            ),
            ActionCard(
                kind = ActionCardKind.AGENT_TRACE,
                title = "Agent · 2/2 verified",
                subtitle = "5/14 calls · 3.1s",
                params = mapOf(
                    "steps_json" to """[{"id":"1","title":"Build helper","state":"PASSED","attempts":1}]""",
                    "calls_used" to "5",
                    "completed" to "true",
                ),
            ),
            ActionCard(
                kind = ActionCardKind.MINI_APP,
                title = "Loan Calculator",
                subtitle = "Interactive mini-app · offline",
                params = mapOf(
                    "html" to "<!DOCTYPE html><html><body><input type=\"range\"><script></script></body></html>",
                    "filename" to "app.html",
                    "title" to "Loan Calculator",
                    "verified" to "true",
                ),
            ),
            ActionCard(
                kind = ActionCardKind.SVG_CHART,
                title = "Monthly Revenue",
                subtitle = "Bar chart · offline",
                params = mapOf(
                    "svg" to "<svg viewBox=\"0 0 200 100\"><rect x=\"10\" y=\"20\" width=\"30\" height=\"80\"/></svg>",
                    "title" to "Monthly Revenue",
                ),
            ),
            ActionCard(
                kind = ActionCardKind.RUN_SUMMARY,
                title = "Build mini-app",
                subtitle = "2/2 steps",
                params = mapOf(
                    "plan_title" to "Build mini-app",
                    "completed_steps" to "2",
                    "total_steps" to "2",
                    "file_count" to "1",
                    "added" to "250",
                    "removed" to "0",
                    "has_mini_app" to "true",
                ),
            ),
        )

        val encoded = ActionCardsJson.encode(cards)
        val decoded = ActionCardsJson.decode(encoded)
        assertEquals(cards, decoded)
    }

    @Test fun decodeNullBlankOrCorruptReturnsEmptyList() {
        assertTrue(ActionCardsJson.decode(null).isEmpty())
        assertTrue(ActionCardsJson.decode("").isEmpty())
        assertTrue(ActionCardsJson.decode("   ").isEmpty())
        assertTrue(ActionCardsJson.decode("{not-an-array}").isEmpty())
        assertTrue(ActionCardsJson.decode("[broken").isEmpty())
    }

    @Test fun decodeSkipsUnknownKindsAndNonObjectElements() {
        val raw = """
            [
              "not-an-object",
              42,
              null,
              {"k":"FUTURE_ACTION","t":"Ignored","s":"Unknown kind"},
              {"t":"Missing kind"},
              {"k":"ALARM","t":"Wake up","s":null,"p":null},
              {"k":"SMS","t":"Text Sam","s":"Running late","p":{"to":"+15550001","body":"Running late"}}
            ]
        """.trimIndent()

        val decoded = ActionCardsJson.decode(raw)
        assertEquals(
            listOf(
                ActionCard(kind = ActionCardKind.ALARM, title = "Wake up", subtitle = "", params = emptyMap()),
                ActionCard(
                    kind = ActionCardKind.SMS,
                    title = "Text Sam",
                    subtitle = "Running late",
                    params = mapOf("to" to "+15550001", "body" to "Running late"),
                ),
            ),
            decoded,
        )
    }
}
