package dev.nanochat.ai.tools

import com.google.mlkit.genai.common.FunctionArgValue
import com.google.mlkit.genai.schema.tools.FunctionDeclaration
import com.google.mlkit.genai.schema.tools.FunctionSchema
import com.google.mlkit.genai.schema.tools.FunctionType
import java.time.Clock
import java.time.DateTimeException
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

/** Returns the current date, time, day of week, and timezone information. */
class DateTimeTool(
    private val clock: Clock = Clock.systemDefaultZone(),
) : NanoTool {

    override val declaration = FunctionDeclaration(
        NAME,
        "Get the current date, time, day of the week, and UTC offset, optionally for a specific IANA timezone.",
        FunctionSchema(
            FunctionType.OBJECT,
            null,
            mapOf(
                "timezone" to FunctionSchema(
                    FunctionType.STRING,
                    "Optional IANA timezone ID such as 'America/New_York', 'Europe/Oslo', or 'UTC'. Defaults to the device's local timezone.",
                ),
            ),
            emptyList(),
        ),
    )

    override val guidanceLine: String =
        "Call $NAME when the user asks for the current date, time, day of the week, or the time in a specific timezone."

    override fun activityLabel(args: Map<String, FunctionArgValue>): String {
        val tz = args.stringArg("timezone")?.trim()?.takeIf { it.isNotEmpty() }
        return if (tz != null) "Checking time in $tz" else "Checking current date and time"
    }

    override suspend fun execute(args: Map<String, FunctionArgValue>): ToolOutput {
        val rawTz = args.stringArg("timezone")?.trim()?.takeIf { it.isNotEmpty() }
        val zone = if (rawTz == null) {
            clock.zone
        } else {
            try {
                ZoneId.of(rawTz)
            } catch (_: DateTimeException) {
                return ToolOutput(
                    mapOf(
                        "error" to "Invalid timezone '$rawTz'. Use an IANA timezone ID such as 'America/New_York', 'Europe/Oslo', or 'UTC'.",
                    ),
                )
            }
        }
        val now = ZonedDateTime.ofInstant(clock.instant(), zone)
        return ToolOutput(
            mapOf(
                "date" to DateTimeFormatter.ISO_LOCAL_DATE.format(now),
                "time" to TIME_FORMATTER.format(now),
                "day_of_week" to now.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH),
                "iso" to DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(now),
                "timezone" to zone.id,
                "utc_offset" to now.offset.id,
            ),
        )
    }

    companion object {
        const val NAME = "getCurrentDatetime"
        private val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT)
    }
}
