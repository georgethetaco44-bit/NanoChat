package dev.nanochat.ai.tools

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import android.provider.CalendarContract
import dev.nanochat.ai.ActionCard
import dev.nanochat.ai.ActionCardKind
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime

/** Builds and launches user-confirmed Android intents from [ActionCard]s. */
object ActionCardLauncher {

    fun parseIsoToEpochMillis(iso: String?): Long? =
        parseIsoToEpochMillis(iso, ZoneId.systemDefault())

    internal fun parseIsoToEpochMillis(iso: String?, defaultZone: ZoneId): Long? {
        val raw = iso?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val normalized = if (raw.length > 10 && raw[10] == ' ') {
            raw.substring(0, 10) + "T" + raw.substring(11)
        } else {
            raw
        }
        runCatching { Instant.parse(normalized).toEpochMilli() }.getOrNull()?.let { return it }
        runCatching { OffsetDateTime.parse(normalized).toInstant().toEpochMilli() }.getOrNull()?.let { return it }
        runCatching { ZonedDateTime.parse(normalized).toInstant().toEpochMilli() }.getOrNull()?.let { return it }
        runCatching { LocalDateTime.parse(normalized).atZone(defaultZone).toInstant().toEpochMilli() }.getOrNull()?.let { return it }
        runCatching { LocalDate.parse(normalized).atStartOfDay(defaultZone).toInstant().toEpochMilli() }.getOrNull()?.let { return it }
        return null
    }

    fun buildIntent(card: ActionCard): Intent? = when (card.kind) {
        ActionCardKind.ALARM -> Intent(AlarmClock.ACTION_SET_ALARM).apply {
            card.params["hour"]?.toIntOrNull()?.let { putExtra(AlarmClock.EXTRA_HOUR, it) }
            card.params["minute"]?.toIntOrNull()?.let { putExtra(AlarmClock.EXTRA_MINUTES, it) }
            card.params["label"]?.takeIf { it.isNotBlank() }?.let { putExtra(AlarmClock.EXTRA_MESSAGE, it) }
            putExtra(AlarmClock.EXTRA_SKIP_UI, false)
        }

        ActionCardKind.TIMER -> Intent(AlarmClock.ACTION_SET_TIMER).apply {
            card.params["seconds"]?.toIntOrNull()?.let { putExtra(AlarmClock.EXTRA_LENGTH, it) }
            card.params["label"]?.takeIf { it.isNotBlank() }?.let { putExtra(AlarmClock.EXTRA_MESSAGE, it) }
            putExtra(AlarmClock.EXTRA_SKIP_UI, false)
        }

        ActionCardKind.CALENDAR_EVENT -> Intent(Intent.ACTION_INSERT).apply {
            data = CalendarContract.Events.CONTENT_URI
            val title = card.params["title"]?.takeIf { it.isNotBlank() } ?: card.title
            if (title.isNotBlank()) putExtra(CalendarContract.Events.TITLE, title)
            parseIsoToEpochMillis(card.params["start_iso"])?.let {
                putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, it)
            }
            parseIsoToEpochMillis(card.params["end_iso"])?.let {
                putExtra(CalendarContract.EXTRA_EVENT_END_TIME, it)
            }
            card.params["location"]?.takeIf { it.isNotBlank() }?.let {
                putExtra(CalendarContract.Events.EVENT_LOCATION, it)
            }
            card.params["description"]?.takeIf { it.isNotBlank() }?.let {
                putExtra(CalendarContract.Events.DESCRIPTION, it)
            }
        }

        ActionCardKind.EMAIL -> {
            val to = card.params["to"]?.trim().orEmpty()
            val encodedTo = Uri.encode(to, "@.,+_-%")
            Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:$encodedTo")).apply {
                if (to.isNotEmpty()) {
                    val recipients = to.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toTypedArray()
                    if (recipients.isNotEmpty()) putExtra(Intent.EXTRA_EMAIL, recipients)
                }
                card.params["subject"]?.takeIf { it.isNotBlank() }?.let { putExtra(Intent.EXTRA_SUBJECT, it) }
                card.params["body"]?.takeIf { it.isNotBlank() }?.let { putExtra(Intent.EXTRA_TEXT, it) }
            }
        }

        ActionCardKind.SMS -> {
            val to = card.params["to"]?.trim().orEmpty()
            Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(to)}")).apply {
                card.params["body"]?.takeIf { it.isNotBlank() }?.let { putExtra("sms_body", it) }
            }
        }

        ActionCardKind.CODE_RUN,
        ActionCardKind.AGENT_TRACE,
        ActionCardKind.MINI_APP,
        ActionCardKind.SVG_CHART,
        ActionCardKind.CODE_PLAN,
        ActionCardKind.SUBAGENT_RUN,
        ActionCardKind.FILE_CHANGES,
        ActionCardKind.RUN_SUMMARY -> null
    }

    fun launch(context: Context, card: ActionCard): Boolean {
        val intent = buildIntent(card) ?: return false
        if (context !is Activity) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }
}
