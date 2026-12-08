package dev.nanochat.ai.tools

import com.google.mlkit.genai.common.FunctionArgValue
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

class DateTimeToolTest {
    private val fixedInstant = Instant.parse("2026-11-20T15:30:45Z")

    @Test fun returnsClockZoneDateTimeWhenTimezoneOmitted() = runTest {
        val tool = DateTimeTool(Clock.fixed(fixedInstant, ZoneId.of("UTC")))
        assertEquals("getCurrentDatetime", DateTimeTool.NAME)
        assertEquals("getCurrentDatetime", tool.declaration.name)
        assertTrue(tool.guidanceLine.contains("getCurrentDatetime"))
        val out = tool.execute(emptyMap())
        assertEquals("2026-11-20", out.result["date"])
        assertEquals("15:30:45", out.result["time"])
        assertEquals("Friday", out.result["day_of_week"])
        assertEquals("2026-11-20T15:30:45Z", out.result["iso"])
        assertEquals("UTC", out.result["timezone"])
        assertEquals("Z", out.result["utc_offset"])
        assertEquals("Checking current date and time", tool.activityLabel(emptyMap()))
    }

    @Test fun convertsToRequestedTimezone() = runTest {
        val tool = DateTimeTool(Clock.fixed(fixedInstant, ZoneId.of("UTC")))
        val args = mapOf("timezone" to FunctionArgValue.StringValue("America/New_York"))
        val out = tool.execute(args)
        assertEquals("2026-11-20", out.result["date"])
        assertEquals("10:30:45", out.result["time"])
        assertEquals("Friday", out.result["day_of_week"])
        assertEquals("2026-11-20T10:30:45-05:00", out.result["iso"])
        assertEquals("America/New_York", out.result["timezone"])
        assertEquals("-05:00", out.result["utc_offset"])
        assertEquals("Checking time in America/New_York", tool.activityLabel(args))
    }

    @Test fun invalidTimezoneReturnsGracefulErrorMap() = runTest {
        val tool = DateTimeTool(Clock.fixed(fixedInstant, ZoneId.of("UTC")))
        val out = tool.execute(mapOf("timezone" to FunctionArgValue.StringValue("Mars/Olympus_Mons")))
        assertTrue(out.result["error"].toString().contains("Invalid timezone"))
    }
}
