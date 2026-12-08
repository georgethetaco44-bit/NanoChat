package dev.nanochat.settings

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

/**
 * Expands dynamic template placeholders inside system prompts (date, time, weekday, clipboard).
 */
object PromptTemplates {
    const val MAX_CLIPBOARD_CHARS = 4_000

    val SUPPORTED_VARIABLES: List<String> = listOf(
        "{{date}}",
        "{{time}}",
        "{{datetime}}",
        "{{weekday}}",
        "{{clipboard}}",
    )

    private val PLACEHOLDER_REGEX = Regex("\\{\\{(date|time|datetime|weekday|clipboard)\\}\\}")
    private val DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US)
    private val TIME_FORMATTER = DateTimeFormatter.ofPattern("HH:mm", Locale.US)

    fun hasClipboardPlaceholder(template: String): Boolean = template.contains("{{clipboard}}")

    fun expand(
        template: String,
        now: ZonedDateTime = ZonedDateTime.now(),
        clipboardProvider: () -> String? = { null },
    ): String {
        if (!template.contains("{{")) return template

        val dateValue by lazy { now.format(DATE_FORMATTER) }
        val timeValue by lazy { now.format(TIME_FORMATTER) }
        val datetimeValue by lazy {
            now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm z", Locale.getDefault()))
        }
        val weekdayValue by lazy {
            now.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.getDefault())
        }
        val clipboardValue by lazy {
            val raw = clipboardProvider()
            if (raw.isNullOrBlank()) "" else raw.take(MAX_CLIPBOARD_CHARS)
        }

        return PLACEHOLDER_REGEX.replace(template) { match ->
            when (match.groupValues[1]) {
                "date" -> dateValue
                "time" -> timeValue
                "datetime" -> datetimeValue
                "weekday" -> weekdayValue
                "clipboard" -> clipboardValue
                else -> match.value
            }
        }
    }
}
