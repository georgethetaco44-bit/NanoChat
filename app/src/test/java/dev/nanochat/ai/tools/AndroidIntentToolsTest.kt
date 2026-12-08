package dev.nanochat.ai.tools

import com.google.mlkit.genai.common.FunctionArgValue
import dev.nanochat.ai.ActionCardKind
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset

class AndroidIntentToolsTest {
    private val registry = ToolRegistry(AndroidIntentTools.all())

    @Test fun registersAllFiveAndroidActionTools() {
        assertEquals(
            setOf("createAlarm", "createTimer", "createCalendarEvent", "draftEmail", "draftSms"),
            registry.tools.map { it.declaration.name }.toSet(),
        )
        for (tool in registry.tools) {
            assertTrue(tool.guidanceLine.contains(tool.declaration.name))
        }
    }

    @Test fun createAlarmProducesCardAndValidatesBounds() = runTest {
        val tool = registry.find("createAlarm")!!
        val ok = tool.execute(
            mapOf(
                "hour" to FunctionArgValue.IntValue(7),
                "minute" to FunctionArgValue.IntValue(5),
                "label" to FunctionArgValue.StringValue("Standup"),
            ),
        )
        assertEquals("ready_for_user_confirmation", ok.result["status"])
        assertEquals(1, ok.actionCards.size)
        val card = ok.actionCards[0]
        assertEquals(ActionCardKind.ALARM, card.kind)
        assertEquals("Alarm · 07:05", card.title)
        assertEquals("Standup", card.subtitle)
        assertEquals(mapOf("hour" to "7", "minute" to "5", "label" to "Standup"), card.params)

        val badHour = tool.execute(mapOf("hour" to FunctionArgValue.IntValue(24), "minute" to FunctionArgValue.IntValue(0)))
        assertTrue(badHour.actionCards.isEmpty())
        assertTrue(badHour.result.containsKey("error"))

        val badMinute = tool.execute(mapOf("hour" to FunctionArgValue.IntValue(8), "minute" to FunctionArgValue.IntValue(-1)))
        assertTrue(badMinute.actionCards.isEmpty())
        assertTrue(badMinute.result.containsKey("error"))
    }

    @Test fun createTimerProducesCardAndValidatesPositiveSeconds() = runTest {
        val tool = registry.find("createTimer")!!
        val ok = tool.execute(
            mapOf(
                "seconds" to FunctionArgValue.IntValue(90),
                "label" to FunctionArgValue.StringValue("Pasta"),
            ),
        )
        assertEquals("ready_for_user_confirmation", ok.result["status"])
        val card = ok.actionCards.single()
        assertEquals(ActionCardKind.TIMER, card.kind)
        assertEquals("Timer · 1m 30s", card.title)
        assertEquals("Pasta", card.subtitle)
        assertEquals(mapOf("seconds" to "90", "label" to "Pasta"), card.params)

        val zero = tool.execute(mapOf("seconds" to FunctionArgValue.IntValue(0)))
        assertTrue(zero.actionCards.isEmpty())
        assertTrue(zero.result.containsKey("error"))
    }

    @Test fun createCalendarEventValidatesTitleAndIsoTimestamps() = runTest {
        val tool = registry.find("createCalendarEvent")!!
        val ok = tool.execute(
            mapOf(
                "title" to FunctionArgValue.StringValue("Dentist"),
                "start_iso" to FunctionArgValue.StringValue("2026-11-20T14:00:00Z"),
                "end_iso" to FunctionArgValue.StringValue("2026-11-20T15:00:00Z"),
                "location" to FunctionArgValue.StringValue("Downtown Clinic"),
            ),
        )
        assertEquals("ready_for_user_confirmation", ok.result["status"])
        val card = ok.actionCards.single()
        assertEquals(ActionCardKind.CALENDAR_EVENT, card.kind)
        assertEquals("Dentist", card.title)
        assertEquals("Downtown Clinic", card.params["location"])

        val badStart = tool.execute(
            mapOf(
                "title" to FunctionArgValue.StringValue("Dentist"),
                "start_iso" to FunctionArgValue.StringValue("not-a-date"),
            ),
        )
        assertTrue(badStart.actionCards.isEmpty())
        assertTrue(badStart.result.containsKey("error"))

        val endBeforeStart = tool.execute(
            mapOf(
                "title" to FunctionArgValue.StringValue("Dentist"),
                "start_iso" to FunctionArgValue.StringValue("2026-11-20T15:00:00Z"),
                "end_iso" to FunctionArgValue.StringValue("2026-11-20T14:00:00Z"),
            ),
        )
        assertTrue(endBeforeStart.actionCards.isEmpty())
        assertTrue(endBeforeStart.result.containsKey("error"))

        val blankTitle = tool.execute(mapOf("title" to FunctionArgValue.StringValue("  ")))
        assertTrue(blankTitle.actionCards.isEmpty())
        assertTrue(blankTitle.result.containsKey("error"))
    }

    @Test fun draftEmailAndSmsRequireContentAndReturnActionCards() = runTest {
        val email = registry.find("draftEmail")!!
        val emailOk = email.execute(
            mapOf(
                "to" to FunctionArgValue.StringValue("alex@example.com"),
                "subject" to FunctionArgValue.StringValue("Status"),
                "body" to FunctionArgValue.StringValue("All on track."),
            ),
        )
        assertEquals(ActionCardKind.EMAIL, emailOk.actionCards.single().kind)
        assertEquals("Status", emailOk.actionCards.single().title)
        assertTrue(email.execute(emptyMap()).result.containsKey("error"))

        val sms = registry.find("draftSms")!!
        val smsOk = sms.execute(
            mapOf(
                "to" to FunctionArgValue.StringValue("+15550100"),
                "body" to FunctionArgValue.StringValue("On my way!"),
            ),
        )
        assertEquals(ActionCardKind.SMS, smsOk.actionCards.single().kind)
        assertEquals("Text to +15550100", smsOk.actionCards.single().title)
        assertTrue(sms.execute(emptyMap()).result.containsKey("error"))
    }

    @Test fun parseIsoToEpochMillisHandlesIsoFormatsAndInvalidInputs() {
        assertEquals(
            Instant.parse("2026-11-20T14:30:00Z").toEpochMilli(),
            ActionCardLauncher.parseIsoToEpochMillis("2026-11-20T14:30:00Z", ZoneOffset.UTC),
        )
        assertEquals(
            Instant.parse("2026-11-20T12:30:00Z").toEpochMilli(),
            ActionCardLauncher.parseIsoToEpochMillis("2026-11-20T14:30:00+02:00", ZoneOffset.UTC),
        )
        assertEquals(
            Instant.parse("2026-11-20T14:30:00Z").toEpochMilli(),
            ActionCardLauncher.parseIsoToEpochMillis("2026-11-20T14:30", ZoneOffset.UTC),
        )
        assertEquals(
            Instant.parse("2026-11-20T14:30:00Z").toEpochMilli(),
            ActionCardLauncher.parseIsoToEpochMillis("2026-11-20 14:30:00", ZoneOffset.UTC),
        )
        assertEquals(
            Instant.parse("2026-11-20T00:00:00Z").toEpochMilli(),
            ActionCardLauncher.parseIsoToEpochMillis("2026-11-20", ZoneOffset.UTC),
        )
        assertNull(ActionCardLauncher.parseIsoToEpochMillis(null, ZoneOffset.UTC))
        assertNull(ActionCardLauncher.parseIsoToEpochMillis("   ", ZoneOffset.UTC))
        assertNull(ActionCardLauncher.parseIsoToEpochMillis("next Tuesday", ZoneOffset.UTC))
    }
}
