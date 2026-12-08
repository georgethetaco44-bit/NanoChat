package dev.nanochat.widget

import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat

/** Origin of a [QuickAskActivity] launch. */
enum class QuickAskSource {
    WIDGET,
    SHARE,
    PROCESS_TEXT,
}

/** One-tap prompt presets shown when shared text or attachments are present. */
enum class QuickAction(val label: String, val instruction: String) {
    SUMMARIZE("Summarize", "Summarize this concisely."),
    EXPLAIN("Explain", "Explain this clearly."),
    CRITIQUE("Critique", "Critique this and point out any gaps or issues."),
    ACTION_ITEMS("Action items", "Extract the key action items."),
}

/** Parsed launch payload for [QuickAskActivity]. */
data class QuickAskPayload(
    val source: QuickAskSource = QuickAskSource.WIDGET,
    val autoVoice: Boolean = false,
    val sharedText: String? = null,
    val sharedSubject: String? = null,
    val streamUri: Uri? = null,
) {
    val hasSharedContext: Boolean
        get() = !sharedText.isNullOrBlank() || streamUri != null
}

/** Pure-Kotlin intermediate parsed fields (unit-testable on the JVM without Android Intent/Uri). */
internal data class ParsedQuickAsk(
    val source: QuickAskSource = QuickAskSource.WIDGET,
    val autoVoice: Boolean = false,
    val sharedText: String? = null,
    val sharedSubject: String? = null,
    val acceptStream: Boolean = false,
)

object QuickAskIntents {

    private const val ACTION_SEND = "android.intent.action.SEND"
    private const val ACTION_PROCESS_TEXT = "android.intent.action.PROCESS_TEXT"

    /** Extracts a [QuickAskPayload] from an incoming [Intent]. */
    fun parse(intent: Intent?): QuickAskPayload {
        if (intent == null) return QuickAskPayload()
        val parsed = parseFields(
            action = intent.action,
            extraVoice = intent.getBooleanExtra(EXTRA_VOICE, false),
            extraText = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString(),
            extraSubject = intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT)?.toString(),
            processText = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString(),
        )
        val streamUri = if (parsed.acceptStream) {
            IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
        } else {
            null
        }
        return QuickAskPayload(
            source = parsed.source,
            autoVoice = parsed.autoVoice,
            sharedText = parsed.sharedText,
            sharedSubject = parsed.sharedSubject,
            streamUri = streamUri,
        )
    }

    /** Pure-Kotlin intent field parser so unit tests never touch `android.content.Intent`. */
    internal fun parseFields(
        action: String?,
        extraVoice: Boolean = false,
        extraText: String? = null,
        extraSubject: String? = null,
        processText: String? = null,
    ): ParsedQuickAsk = when (action) {
        ACTION_SEND -> {
            val text = extraText?.trim()?.ifEmpty { null }
            val subject = extraSubject?.trim()?.ifEmpty { null }
            val resolvedText = text ?: subject
            val resolvedSubject = if (text != null) subject else null
            ParsedQuickAsk(
                source = QuickAskSource.SHARE,
                autoVoice = false,
                sharedText = resolvedText,
                sharedSubject = resolvedSubject,
                acceptStream = true,
            )
        }
        ACTION_PROCESS_TEXT -> {
            val selected = processText?.trim()?.ifEmpty { null }
            ParsedQuickAsk(
                source = QuickAskSource.PROCESS_TEXT,
                autoVoice = false,
                sharedText = selected,
                sharedSubject = null,
                acceptStream = false,
            )
        }
        else -> {
            val wantsVoice = extraVoice || action == QuickAskActivity.ACTION_QUICK_ASK_VOICE
            ParsedQuickAsk(
                source = QuickAskSource.WIDGET,
                autoVoice = wantsVoice,
                sharedText = null,
                sharedSubject = null,
                acceptStream = false,
            )
        }
    }

    /**
     * Combines an optional [subject] and [text] into a single normalized shared context string,
     * avoiding duplicate subject headers when [text] already starts with [subject].
     */
    fun formatSharedContext(text: String?, subject: String?): String? {
        val cleanText = text?.trim()?.ifEmpty { null }
        val cleanSubject = subject?.trim()?.ifEmpty { null }
        return when {
            cleanText == null && cleanSubject == null -> null
            cleanSubject == null -> cleanText
            cleanText == null -> cleanSubject
            cleanText.contains(cleanSubject, ignoreCase = true) -> cleanText
            else -> "$cleanSubject\n\n$cleanText"
        }
    }

    /**
     * Builds the final user message sent to [dev.nanochat.chat.ChatGenerator].
     *
     * - If [sharedContext] is null/blank, returns trimmed [userPrompt].
     * - If [userPrompt] is blank, returns trimmed [sharedContext].
     * - Otherwise combines `[userPrompt]\n\n[sharedContext]` (unless [userPrompt] already includes it).
     */
    fun buildPrompt(userPrompt: String, sharedContext: String?): String {
        val trimmedUser = userPrompt.trim()
        val trimmedContext = sharedContext?.trim().orEmpty()
        return when {
            trimmedContext.isEmpty() -> trimmedUser
            trimmedUser.isEmpty() -> trimmedContext
            trimmedUser.contains(trimmedContext) -> trimmedUser
            else -> "$trimmedUser\n\n$trimmedContext"
        }
    }

    /** Builds the prompt for a 1-tap [QuickAction] chip against [sharedContext] (or attachments). */
    fun buildQuickActionPrompt(action: QuickAction, sharedContext: String?): String =
        buildPrompt(action.instruction, sharedContext)

    const val SUMMARIZE_WEBPAGE_PROMPT = "Summarize this webpage concisely."

    /** Formats a fetched webpage's [title], [url], and extracted [content] as shared context. */
    fun formatFetchedPageContext(title: String, url: String, content: String): String {
        val cleanTitle = title.trim()
        val cleanUrl = url.trim()
        val cleanContent = content.trim()
        val header = buildList {
            if (cleanTitle.isNotEmpty()) add(cleanTitle)
            if (cleanUrl.isNotEmpty() && cleanUrl != cleanTitle) add(cleanUrl)
        }.joinToString("\n")
        return when {
            header.isEmpty() -> cleanContent
            cleanContent.isEmpty() -> header
            else -> "$header\n\n$cleanContent"
        }
    }
}
