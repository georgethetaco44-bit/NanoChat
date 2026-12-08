package dev.nanochat.ai.tools

import com.google.mlkit.genai.common.FunctionArgValue
import com.google.mlkit.genai.schema.tools.FunctionDeclaration
import com.google.mlkit.genai.schema.tools.FunctionSchema
import com.google.mlkit.genai.schema.tools.FunctionType
import dev.nanochat.ai.ActionCard
import dev.nanochat.ai.ActionCardKind
import java.util.Locale

/**
 * Tools that prepare user-confirmed Android actions (alarms, timers, calendar events, email, SMS)
 * as [ActionCard]s without launching system intents automatically.
 */
object AndroidIntentTools {
    fun all(): List<NanoTool> = listOf(
        CreateAlarmTool(),
        CreateTimerTool(),
        CreateCalendarEventTool(),
        DraftEmailTool(),
        DraftSmsTool(),
    )

    private class CreateAlarmTool : NanoTool {
        override val declaration = FunctionDeclaration(
            NAME_CREATE_ALARM,
            "Prepare an alarm card for the user to confirm in their Clock app. Does not set the alarm silently.",
            FunctionSchema(
                FunctionType.OBJECT,
                null,
                mapOf(
                    "hour" to FunctionSchema(FunctionType.INTEGER, "Hour of the day in 24-hour format (0 to 23)"),
                    "minute" to FunctionSchema(FunctionType.INTEGER, "Minute of the hour (0 to 59)"),
                    "label" to FunctionSchema(FunctionType.STRING, "Optional label for the alarm"),
                ),
                listOf("hour", "minute"),
            ),
        )

        override val guidanceLine: String =
            "Call $NAME_CREATE_ALARM when the user asks to set an alarm; confirm the prepared card briefly."

        override fun activityLabel(args: Map<String, FunctionArgValue>): String = "Preparing alarm"

        override suspend fun execute(args: Map<String, FunctionArgValue>): ToolOutput {
            val hour = args.intArg("hour")
            val minute = args.intArg("minute")
            if (hour == null || hour !in 0..23) {
                return ToolOutput(mapOf("error" to "Parameter 'hour' must be an integer from 0 to 23."))
            }
            if (minute == null || minute !in 0..59) {
                return ToolOutput(mapOf("error" to "Parameter 'minute' must be an integer from 0 to 59."))
            }
            val label = args.stringArg("label")?.trim()?.takeIf { it.isNotEmpty() }.orEmpty()
            val formattedTime = String.format(Locale.ROOT, "%02d:%02d", hour, minute)
            val params = buildMap {
                put("hour", hour.toString())
                put("minute", minute.toString())
                if (label.isNotEmpty()) put("label", label)
            }
            val card = ActionCard(
                kind = ActionCardKind.ALARM,
                title = "Alarm · $formattedTime",
                subtitle = label,
                params = params,
            )
            return ToolOutput(
                result = buildMap {
                    put("status", STATUS_READY)
                    put("kind", card.kind.name)
                    put("time", formattedTime)
                    if (label.isNotEmpty()) put("label", label)
                },
                actionCards = listOf(card),
            )
        }
    }

    private class CreateTimerTool : NanoTool {
        override val declaration = FunctionDeclaration(
            NAME_CREATE_TIMER,
            "Prepare a countdown timer card for the user to confirm in their Clock app.",
            FunctionSchema(
                FunctionType.OBJECT,
                null,
                mapOf(
                    "seconds" to FunctionSchema(FunctionType.INTEGER, "Duration in seconds (must be > 0)"),
                    "label" to FunctionSchema(FunctionType.STRING, "Optional label for the timer"),
                ),
                listOf("seconds"),
            ),
        )

        override val guidanceLine: String =
            "Call $NAME_CREATE_TIMER when the user asks to start or set a countdown timer."

        override fun activityLabel(args: Map<String, FunctionArgValue>): String = "Preparing timer"

        override suspend fun execute(args: Map<String, FunctionArgValue>): ToolOutput {
            val seconds = args.intArg("seconds")
            if (seconds == null || seconds <= 0) {
                return ToolOutput(mapOf("error" to "Parameter 'seconds' must be a positive integer."))
            }
            val label = args.stringArg("label")?.trim()?.takeIf { it.isNotEmpty() }.orEmpty()
            val duration = formatDuration(seconds)
            val params = buildMap {
                put("seconds", seconds.toString())
                if (label.isNotEmpty()) put("label", label)
            }
            val card = ActionCard(
                kind = ActionCardKind.TIMER,
                title = "Timer · $duration",
                subtitle = label,
                params = params,
            )
            return ToolOutput(
                result = buildMap {
                    put("status", STATUS_READY)
                    put("kind", card.kind.name)
                    put("seconds", seconds)
                    put("duration", duration)
                    if (label.isNotEmpty()) put("label", label)
                },
                actionCards = listOf(card),
            )
        }
    }

    private class CreateCalendarEventTool : NanoTool {
        override val declaration = FunctionDeclaration(
            NAME_CREATE_CALENDAR_EVENT,
            "Prepare a calendar event card for the user to confirm in their Calendar app.",
            FunctionSchema(
                FunctionType.OBJECT,
                null,
                mapOf(
                    "title" to FunctionSchema(FunctionType.STRING, "Event title"),
                    "start_iso" to FunctionSchema(FunctionType.STRING, "Optional start date/time in ISO-8601 format, e.g. 2026-11-20T14:00:00"),
                    "end_iso" to FunctionSchema(FunctionType.STRING, "Optional end date/time in ISO-8601 format"),
                    "location" to FunctionSchema(FunctionType.STRING, "Optional event location"),
                    "description" to FunctionSchema(FunctionType.STRING, "Optional event description or notes"),
                ),
                listOf("title"),
            ),
        )

        override val guidanceLine: String =
            "Call $NAME_CREATE_CALENDAR_EVENT when the user wants to schedule a meeting, appointment, or calendar event."

        override fun activityLabel(args: Map<String, FunctionArgValue>): String = "Preparing calendar event"

        override suspend fun execute(args: Map<String, FunctionArgValue>): ToolOutput {
            val title = args.stringArg("title")?.trim()?.takeIf { it.isNotEmpty() }
                ?: return ToolOutput(mapOf("error" to "Parameter 'title' is required."))
            val startIso = args.stringArg("start_iso")?.trim()?.takeIf { it.isNotEmpty() }
            val endIso = args.stringArg("end_iso")?.trim()?.takeIf { it.isNotEmpty() }
            val location = args.stringArg("location")?.trim()?.takeIf { it.isNotEmpty() }
            val description = args.stringArg("description")?.trim()?.takeIf { it.isNotEmpty() }

            val startMillis = if (startIso != null) {
                ActionCardLauncher.parseIsoToEpochMillis(startIso)
                    ?: return ToolOutput(
                        mapOf("error" to "Invalid 'start_iso' format '$startIso'. Use ISO-8601 like 2026-11-20T14:00:00."),
                    )
            } else {
                null
            }
            val endMillis = if (endIso != null) {
                ActionCardLauncher.parseIsoToEpochMillis(endIso)
                    ?: return ToolOutput(
                        mapOf("error" to "Invalid 'end_iso' format '$endIso'. Use ISO-8601 like 2026-11-20T15:00:00."),
                    )
            } else {
                null
            }
            if (startMillis != null && endMillis != null && endMillis < startMillis) {
                return ToolOutput(mapOf("error" to "'end_iso' cannot be earlier than 'start_iso'."))
            }

            val params = buildMap {
                put("title", title)
                startIso?.let { put("start_iso", it) }
                endIso?.let { put("end_iso", it) }
                location?.let { put("location", it) }
                description?.let { put("description", it) }
            }
            val subtitle = listOfNotNull(startIso, location).joinToString(" · ")
            val card = ActionCard(
                kind = ActionCardKind.CALENDAR_EVENT,
                title = title,
                subtitle = subtitle,
                params = params,
            )
            return ToolOutput(
                result = buildMap {
                    put("status", STATUS_READY)
                    put("kind", card.kind.name)
                    put("title", title)
                    startIso?.let { put("start_iso", it) }
                    endIso?.let { put("end_iso", it) }
                    location?.let { put("location", it) }
                },
                actionCards = listOf(card),
            )
        }
    }

    private class DraftEmailTool : NanoTool {
        override val declaration = FunctionDeclaration(
            NAME_DRAFT_EMAIL,
            "Prepare an email draft card for the user to confirm in their email app.",
            FunctionSchema(
                FunctionType.OBJECT,
                null,
                mapOf(
                    "to" to FunctionSchema(FunctionType.STRING, "Optional recipient email address(es)"),
                    "subject" to FunctionSchema(FunctionType.STRING, "Optional email subject"),
                    "body" to FunctionSchema(FunctionType.STRING, "Optional email body"),
                ),
                emptyList(),
            ),
        )

        override val guidanceLine: String =
            "Call $NAME_DRAFT_EMAIL when the user wants to compose or send an email."

        override fun activityLabel(args: Map<String, FunctionArgValue>): String = "Preparing email draft"

        override suspend fun execute(args: Map<String, FunctionArgValue>): ToolOutput {
            val to = args.stringArg("to")?.trim()?.takeIf { it.isNotEmpty() }.orEmpty()
            val subject = args.stringArg("subject")?.trim()?.takeIf { it.isNotEmpty() }.orEmpty()
            val body = args.stringArg("body")?.trim()?.takeIf { it.isNotEmpty() }.orEmpty()
            if (to.isEmpty() && subject.isEmpty() && body.isEmpty()) {
                return ToolOutput(mapOf("error" to "Provide at least one of 'to', 'subject', or 'body'."))
            }
            val params = buildMap {
                if (to.isNotEmpty()) put("to", to)
                if (subject.isNotEmpty()) put("subject", subject)
                if (body.isNotEmpty()) put("body", body)
            }
            val title = when {
                subject.isNotEmpty() -> subject
                to.isNotEmpty() -> "Email to $to"
                else -> "Email draft"
            }
            val subtitle = buildList {
                if (to.isNotEmpty()) add("To: $to")
                if (body.isNotEmpty()) add(body.take(80))
            }.joinToString(" · ")
            val card = ActionCard(
                kind = ActionCardKind.EMAIL,
                title = title,
                subtitle = subtitle,
                params = params,
            )
            return ToolOutput(
                result = buildMap {
                    put("status", STATUS_READY)
                    put("kind", card.kind.name)
                    if (to.isNotEmpty()) put("to", to)
                    if (subject.isNotEmpty()) put("subject", subject)
                },
                actionCards = listOf(card),
            )
        }
    }

    private class DraftSmsTool : NanoTool {
        override val declaration = FunctionDeclaration(
            NAME_DRAFT_SMS,
            "Prepare an SMS text message draft card for the user to confirm in their Messages app.",
            FunctionSchema(
                FunctionType.OBJECT,
                null,
                mapOf(
                    "to" to FunctionSchema(FunctionType.STRING, "Optional recipient phone number or contact"),
                    "body" to FunctionSchema(FunctionType.STRING, "Optional text message body"),
                ),
                emptyList(),
            ),
        )

        override val guidanceLine: String =
            "Call $NAME_DRAFT_SMS when the user wants to send a text or SMS message."

        override fun activityLabel(args: Map<String, FunctionArgValue>): String = "Preparing text message"

        override suspend fun execute(args: Map<String, FunctionArgValue>): ToolOutput {
            val to = args.stringArg("to")?.trim()?.takeIf { it.isNotEmpty() }.orEmpty()
            val body = args.stringArg("body")?.trim()?.takeIf { it.isNotEmpty() }.orEmpty()
            if (to.isEmpty() && body.isEmpty()) {
                return ToolOutput(mapOf("error" to "Provide at least one of 'to' or 'body'."))
            }
            val params = buildMap {
                if (to.isNotEmpty()) put("to", to)
                if (body.isNotEmpty()) put("body", body)
            }
            val title = if (to.isNotEmpty()) "Text to $to" else "Text message draft"
            val card = ActionCard(
                kind = ActionCardKind.SMS,
                title = title,
                subtitle = body.take(100),
                params = params,
            )
            return ToolOutput(
                result = buildMap {
                    put("status", STATUS_READY)
                    put("kind", card.kind.name)
                    if (to.isNotEmpty()) put("to", to)
                },
                actionCards = listOf(card),
            )
        }
    }

    private fun formatDuration(totalSeconds: Int): String {
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val secs = totalSeconds % 60
        return buildList {
            if (hours > 0) add("${hours}h")
            if (minutes > 0) add("${minutes}m")
            if (secs > 0 || isEmpty()) add("${secs}s")
        }.joinToString(" ")
    }

    const val NAME_CREATE_ALARM = "createAlarm"
    const val NAME_CREATE_TIMER = "createTimer"
    const val NAME_CREATE_CALENDAR_EVENT = "createCalendarEvent"
    const val NAME_DRAFT_EMAIL = "draftEmail"
    const val NAME_DRAFT_SMS = "draftSms"
    private const val STATUS_READY = "ready_for_user_confirmation"
}
